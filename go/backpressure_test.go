package ktbuf_test

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	ktbuf "github.com/latenighthack/ktbuf/go"
	pb "github.com/latenighthack/ktbuf/go/internal/conformance"
	"github.com/latenighthack/ktbuf/go/internal/fixture"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

const floodFrames = 1500

// slowService consumes requests slowly and checks that they arrive complete and in order.
type slowService struct {
	fixture.Service
	delay time.Duration
}

func (s slowService) ClientStream(stream grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error {
	var count int32
	for {
		request, err := stream.Recv()
		if errors.Is(err, io.EOF) {
			return stream.SendAndClose(&pb.AllTypes{FInt32: count})
		}
		if err != nil {
			return err
		}
		count++
		if request.GetFInt32() != count {
			return status.Errorf(codes.DataLoss, "request %d arrived as %d", count, request.GetFInt32())
		}
		if count%8 == 0 {
			time.Sleep(s.delay)
		}
	}
}

func (s slowService) ServerStream(request *pb.AllTypes, stream grpc.ServerStreamingServer[pb.AllTypes]) error {
	for i := int32(1); i <= request.GetFInt32(); i++ {
		if err := stream.Send(&pb.AllTypes{FInt32: i, FBytes: request.GetFBytes()}); err != nil {
			return err
		}
	}
	return nil
}

func TestClientFloodIsFlowControlled(t *testing.T) {
	base := start(t, slowService{delay: time.Millisecond})
	ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(base+api+"ClientStream", "http"), &websocket.DialOptions{Subprotocols: []string{protocol}})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	for i := int32(1); i <= floodFrames; i++ {
		write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: i}))
	}
	write(t, ctx, conn, websocket.MessageText, []byte("ktbuf.requests.end"))
	read(t, ctx, conn, floodFrames)
	closeStatus(t, ctx, conn, 1000)
}

// More than the pending byte budget (32 MiB) in large frames: the reader waits for the handler instead of failing.
func TestClientFloodBeyondByteBudget(t *testing.T) {
	base := start(t, slowService{delay: 50 * time.Millisecond})
	ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(base+api+"ClientStream", "http"), &websocket.DialOptions{Subprotocols: []string{protocol}})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	conn.SetReadLimit(-1)
	payload := make([]byte, 1<<20)
	const frames = 48
	for i := int32(1); i <= frames; i++ {
		write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: i, FBytes: payload}))
	}
	write(t, ctx, conn, websocket.MessageText, []byte("ktbuf.requests.end"))
	read(t, ctx, conn, frames)
	closeStatus(t, ctx, conn, 1000)
}

func TestServerBurstToSlowClient(t *testing.T) {
	base := start(t, slowService{})
	conn, _ := dial(t, base+api+"ServerStream", protocol)
	ctx, cancel := context.WithTimeout(t.Context(), 60*time.Second)
	defer cancel()
	write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: floodFrames, FBytes: make([]byte, 512)}))
	for i := int32(1); i <= floodFrames; i++ {
		if i%8 == 0 {
			time.Sleep(time.Millisecond)
		}
		read(t, ctx, conn, i)
	}
	closeStatus(t, ctx, conn, 1000)
}

// stallingService receives one request and then stops reading until the test decides how the call ends.
type stallingService struct {
	fixture.Service
	stalled chan struct{}
	release chan struct{}
	outcome func(grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error
}

func (s stallingService) ClientStream(stream grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error {
	if _, err := stream.Recv(); err != nil {
		return err
	}
	close(s.stalled)
	select {
	case <-s.release:
	case <-stream.Context().Done():
	}
	return s.outcome(stream)
}

// startTracked serves like start but reports when every ServeHTTP call (and so the stream's reader) has returned.
func startTracked(t *testing.T, service pb.ConformanceServer, options ...ktbuf.Option) (string, *atomic.Int32) {
	t.Helper()
	server := ktbuf.NewServer(options...)
	pb.RegisterConformanceServer(server, service)
	var active atomic.Int32
	httpServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		active.Add(1)
		defer active.Add(-1)
		server.ServeHTTP(w, r)
	}))
	t.Cleanup(httpServer.Close)
	return httpServer.URL, &active
}

// flood writes requests until the server stops reading, and returns once writes have stalled.
func flood(t *testing.T, ctx context.Context, conn *websocket.Conn) {
	t.Helper()
	var written atomic.Int64
	go func() {
		body := encode(t, &pb.AllTypes{FInt32: 1, FBytes: make([]byte, 1024)})
		for {
			if conn.Write(ctx, websocket.MessageBinary, body) != nil {
				return
			}
			written.Add(1)
		}
	}()
	last := int64(-1)
	for {
		select {
		case <-ctx.Done():
			t.Fatal("writes never stalled")
		case <-time.After(200 * time.Millisecond):
		}
		now := written.Load()
		if now == last && now > 64 {
			return
		}
		last = now
	}
}

func awaitReturned(t *testing.T, ctx context.Context, active *atomic.Int32) {
	t.Helper()
	for active.Load() != 0 {
		select {
		case <-ctx.Done():
			t.Fatal("stream handler did not return while its reader was blocked")
		case <-time.After(10 * time.Millisecond):
		}
	}
}

func TestBlockedReaderEndsWithHandler(t *testing.T) {
	service := stallingService{stalled: make(chan struct{}), release: make(chan struct{}),
		outcome: func(grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error {
			return status.Error(codes.Aborted, "stopped early")
		}}
	base, active := startTracked(t, service)
	conn, ctx := dialFor(t, base+api+"ClientStream", 30*time.Second)
	write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: 1}))
	<-service.stalled
	flood(t, ctx, conn)
	close(service.release)
	closeStatus(t, ctx, conn, 4000+websocket.StatusCode(codes.Aborted))
	awaitReturned(t, ctx, active)
}

func TestBlockedReaderEndsOnHandlerCancellation(t *testing.T) {
	cancels := make(chan context.CancelFunc, 1)
	service := stallingService{stalled: make(chan struct{}), release: make(chan struct{}),
		outcome: func(stream grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error {
			return stream.Context().Err()
		}}
	base, active := startTracked(t, service, ktbuf.WithAuthenticator(func(ctx context.Context) (context.Context, error) {
		ctx, cancel := context.WithCancel(ctx)
		cancels <- cancel
		return ctx, nil
	}))
	conn, ctx := dialFor(t, base+api+"ClientStream", 30*time.Second)
	write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: 1}))
	<-service.stalled
	flood(t, ctx, conn)
	(<-cancels)()
	closeStatus(t, ctx, conn, 4000+websocket.StatusCode(codes.Canceled))
	awaitReturned(t, ctx, active)
}

func TestBlockedReaderEndsOnDisconnect(t *testing.T) {
	failures := make(chan error, 1)
	service := stallingService{stalled: make(chan struct{}), release: make(chan struct{}),
		outcome: func(stream grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error {
			for {
				if _, err := stream.Recv(); err != nil {
					failures <- err
					return err
				}
			}
		}}
	base, active := startTracked(t, service)
	conn, ctx := dialFor(t, base+api+"ClientStream", 30*time.Second)
	write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: 1}))
	<-service.stalled
	flood(t, ctx, conn)
	_ = conn.CloseNow()
	close(service.release)
	select {
	case err := <-failures:
		if errors.Is(err, io.EOF) {
			t.Fatal("a disconnect must not look like a request half-close")
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	awaitReturned(t, ctx, active)
}

func dialFor(t *testing.T, path string, timeout time.Duration) (*websocket.Conn, context.Context) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), timeout)
	t.Cleanup(cancel)
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(path, "http"), &websocket.DialOptions{Subprotocols: []string{protocol}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	return conn, ctx
}
