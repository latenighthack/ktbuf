package ktbuf

import (
	"bufio"
	"context"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

const (
	streamProtocol = "ktbuf.stream.v1"
	requestsEnd    = "ktbuf.requests.end"
	// Requests read from the socket but not yet received by the handler. When either bound is reached the reader stops
	// reading the socket until the handler catches up, so TCP flow control pushes back on the client.
	pendingRequestMessages = 64
	pendingRequestBytes    = 2 * defaultMaxMessageBytes
)

func (s *Server) serveStream(w http.ResponseWriter, r *http.Request, ctx context.Context, call route) {
	var authContext context.Context
	authErr := recoverCall(func() error {
		var err error
		authContext, err = s.authorize(ctx)
		return err
	})
	if _, isStatus := status.FromError(authErr); authErr != nil && isStatus && s.rejectHandshakes {
		writeStatus(w, rpcStatus(authErr))
		return
	}
	upgrade := &upgradeWriter{ResponseWriter: w}
	conn, err := websocket.Accept(upgrade, r, &websocket.AcceptOptions{
		Subprotocols: []string{streamProtocol},
		// ServeHTTP has already validated the origin for both transports.
		InsecureSkipVerify: true,
	})
	if err != nil {
		return
	}
	defer conn.CloseNow()
	details := conn.Subprotocol() == streamProtocol && offeredProtocol(r, statusDetailsProtocol)
	if authErr != nil {
		finishStream(conn, upgrade.conn, details, authErr)
		return
	}

	// Keep the socket context alive when cancelling the handler on a protocol
	// error, so the terminal status can still be written to the connection.
	socketContext, stopSocket := context.WithCancel(r.Context())
	defer stopSocket()
	handlerContext, cancelHandler := context.WithCancelCause(authContext)
	defer cancelHandler(nil)
	// The reader blocks while the handler has not drained its input (flow control). These waits end when the
	// handler is cancelled or has returned, so a blocked reader never outlives the call.
	waitContext, stopWaiting := context.WithCancel(socketContext)
	defer stopWaiting()
	stopAfterHandler := context.AfterFunc(handlerContext, stopWaiting)
	defer stopAfterHandler()
	stream := &serverStream{
		ctx: handlerContext, socketContext: socketContext, waitContext: waitContext, conn: conn, desc: call.stream,
		maxBytes: s.maxMessageBytes, incoming: make(chan []byte, pendingRequestMessages),
		pending: newByteBudget(int64(max(pendingRequestBytes, s.maxMessageBytes))),
	}
	conn.SetReadLimit(-1) // readMessage applies our limit and preserves the ktbuf status code.
	readerDone := make(chan struct{})
	go func() {
		defer close(readerDone)
		cancelHandler(stream.readRequests(socketContext))
	}()

	err = recoverCall(func() error {
		if s.streamInterceptor == nil {
			return call.stream.Handler(call.impl, stream)
		}
		info := &grpc.StreamServerInfo{
			FullMethod: call.method, IsClientStream: call.stream.ClientStreams, IsServerStream: call.stream.ServerStreams,
		}
		return s.streamInterceptor(call.impl, stream, info, call.stream.Handler)
	})
	if cause := context.Cause(handlerContext); cause != nil {
		err = cause
	}
	if err == nil && stream.failure != nil {
		err = stream.failure
	}
	if err == nil && !call.stream.ServerStreams && stream.sent != 1 {
		err = status.Error(codes.DataLoss, "Expected exactly one RPC response")
	}
	// The outcome is fixed; release a reader that is waiting for the handler to drain its input.
	stopWaiting()
	finishStream(conn, upgrade.conn, details, err)
	stopSocket()
	<-readerDone
}

func offeredProtocol(r *http.Request, protocol string) bool {
	for _, value := range r.Header.Values("Sec-WebSocket-Protocol") {
		for token := range strings.SplitSeq(value, ",") {
			if strings.TrimSpace(token) == protocol {
				return true
			}
		}
	}
	return false
}

// Keep the close handshake bounded even if a peer stops in the middle of a message.
type upgradeWriter struct {
	http.ResponseWriter
	conn net.Conn
}

func (w *upgradeWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	conn, rw, err := http.NewResponseController(w.ResponseWriter).Hijack()
	w.conn = conn
	return conn, rw, err
}

func (w *upgradeWriter) WriteHeaderNow() {
	if writer, ok := w.ResponseWriter.(interface{ WriteHeaderNow() }); ok {
		writer.WriteHeaderNow()
	}
}

func finishStream(conn *websocket.Conn, transport net.Conn, details bool, err error) {
	_ = transport.SetDeadline(time.Now().Add(5 * time.Second))
	st := rpcStatus(err)
	if st.Code() == codes.OK {
		_ = conn.Close(websocket.StatusNormalClosure, "")
		return
	}
	if details {
		if value := encodedDetails(st, maxStatusMarker-len(statusMarkerPrefix)); value != "" {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			_ = conn.Write(ctx, websocket.MessageText, []byte(statusMarkerPrefix+value))
			cancel()
		}
	}
	_ = conn.Close(websocket.StatusCode(4000+st.Code()), closeReason(st.Message()))
}

type serverStream struct {
	ctx           context.Context
	socketContext context.Context
	waitContext   context.Context // Ends the reader's flow-control waits.
	conn          *websocket.Conn
	desc          *grpc.StreamDesc
	maxBytes      int
	incoming      chan []byte
	pending       *byteBudget // Bytes in incoming.
	sent          int
	failure       error // SendMsg and its final status are read on the send side.
}

var _ grpc.ServerStream = (*serverStream)(nil)

func (s *serverStream) Context() context.Context   { return s.ctx }
func (*serverStream) SetHeader(metadata.MD) error  { return responseMetadataError }
func (*serverStream) SendHeader(metadata.MD) error { return responseMetadataError }
func (*serverStream) SetTrailer(metadata.MD)       {}

func (s *serverStream) SendMsg(src any) error {
	if cause := context.Cause(s.ctx); cause != nil {
		return cause
	}
	if s.failure != nil {
		return s.failure
	}
	if !s.desc.ServerStreams && s.sent != 0 {
		s.failure = status.Error(codes.DataLoss, "Expected exactly one RPC response")
		return s.failure
	}
	body, err := encodeMessage(src, s.maxBytes)
	if err == nil {
		ctx, cancel := context.WithTimeout(s.socketContext, 30*time.Second)
		err = s.conn.Write(ctx, websocket.MessageBinary, body)
		cancel()
	}
	if err != nil {
		s.failure = err
		return err
	}
	s.sent++
	return nil
}

func (s *serverStream) RecvMsg(dst any) error {
	if cause := context.Cause(s.ctx); cause != nil {
		return cause
	}
	select {
	case <-s.ctx.Done():
		return context.Cause(s.ctx)
	case body, open := <-s.incoming:
		if !open {
			return io.EOF
		}
		s.pending.release(int64(len(body)))
		return decodeMessage(body, dst)
	}
}

func (s *serverStream) readRequests(ctx context.Context) error {
	ended := false
	received := false
	for {
		kind, reader, err := s.conn.Reader(ctx)
		if err != nil {
			return context.Canceled
		}
		if ended || (!s.desc.ClientStreams && received) {
			return status.Error(codes.InvalidArgument, "Unexpected RPC message after final request")
		}
		if kind == websocket.MessageText {
			if !s.desc.ClientStreams || s.conn.Subprotocol() != streamProtocol {
				return status.Error(codes.InvalidArgument, "Unexpected RPC text message")
			}
			body, err := readMessage(reader, len(requestsEnd))
			if err != nil || string(body) != requestsEnd {
				return status.Error(codes.InvalidArgument, "Unexpected RPC text message")
			}
			ended = true
			close(s.incoming)
			continue
		}
		body, err := readMessage(reader, s.maxBytes)
		if err != nil {
			return err
		}
		received = true
		// Flow control: wait (without reading the socket) until the handler has room for this request.
		if err := s.pending.acquire(s.waitContext, int64(len(body))); err != nil {
			return err
		}
		select {
		case s.incoming <- body:
		case <-s.waitContext.Done():
			return context.Canceled
		}
		if !s.desc.ClientStreams {
			close(s.incoming)
		}
	}
}

// byteBudget bounds the bytes queued between the socket reader and the handler.
type byteBudget struct {
	mu      sync.Mutex
	limit   int64
	used    int64
	changed chan struct{} // Closed and replaced on every release.
}

func newByteBudget(limit int64) *byteBudget {
	return &byteBudget{limit: limit, changed: make(chan struct{})}
}

// acquire waits until n more bytes fit. Only a single message larger than the whole budget is an error.
func (b *byteBudget) acquire(ctx context.Context, n int64) error {
	if n > b.limit {
		return status.Error(codes.ResourceExhausted, "Request exceeds the pending byte limit")
	}
	for {
		b.mu.Lock()
		if b.used+n <= b.limit {
			b.used += n
			b.mu.Unlock()
			return nil
		}
		changed := b.changed
		b.mu.Unlock()
		select {
		case <-changed:
		case <-ctx.Done():
			return context.Canceled
		}
	}
}

func (b *byteBudget) release(n int64) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.used -= n
	close(b.changed)
	b.changed = make(chan struct{})
}
