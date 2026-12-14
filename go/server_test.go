package ktbuf_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	ktbuf "github.com/latenighthack/ktbuf/go"
	pb "github.com/latenighthack/ktbuf/go/internal/conformance"
	"github.com/latenighthack/ktbuf/go/internal/fixture"
	statuspb "google.golang.org/genproto/googleapis/rpc/status"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"
)

const (
	api             = "/api/conformance.v1.Conformance/"
	protocol        = "ktbuf.stream.v1"
	detailsProtocol = "ktbuf.status-details.v1"
)

func start(t *testing.T, service pb.ConformanceServer, options ...ktbuf.Option) string {
	t.Helper()
	server := ktbuf.NewServer(options...)
	pb.RegisterConformanceServer(server, service)
	httpServer := httptest.NewServer(server)
	t.Cleanup(httpServer.Close)
	return httpServer.URL
}

func encode(t *testing.T, message proto.Message) []byte {
	t.Helper()
	body, err := proto.Marshal(message)
	if err != nil {
		t.Fatal(err)
	}
	return body
}

func post(t *testing.T, target string, body []byte, headers http.Header) (*http.Response, []byte) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, target, bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	request.Header = headers.Clone()
	if request.Header == nil {
		request.Header = make(http.Header)
	}
	request.Header.Set("Content-Type", "application/proto")
	resp, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	return resp, data
}

func requireStatus(t *testing.T, resp *http.Response, code int, grpcStatus string) {
	t.Helper()
	if resp.StatusCode != code || resp.Header.Get("grpc-status") != grpcStatus {
		t.Fatalf("got HTTP %d and grpc-status %q, want %d and %q", resp.StatusCode, resp.Header.Get("grpc-status"), code, grpcStatus)
	}
}

func dial(t *testing.T, path string, protocols ...string) (*websocket.Conn, context.Context) {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	t.Cleanup(cancel)
	conn, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(path, "http"), &websocket.DialOptions{Subprotocols: protocols})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	return conn, ctx
}

func write(t *testing.T, ctx context.Context, c *websocket.Conn, kind websocket.MessageType, body []byte) {
	t.Helper()
	if err := c.Write(ctx, kind, body); err != nil {
		t.Fatal(err)
	}
}

func read(t *testing.T, ctx context.Context, c *websocket.Conn, expected int32) {
	t.Helper()
	kind, body, err := c.Read(ctx)
	message := &pb.AllTypes{}
	if err != nil || kind != websocket.MessageBinary || proto.Unmarshal(body, message) != nil || message.GetFInt32() != expected {
		t.Fatalf("expected binary response %d, got %v %v %v", expected, kind, message, err)
	}
}

func closeStatus(t *testing.T, ctx context.Context, c *websocket.Conn, expected websocket.StatusCode) {
	t.Helper()
	_, _, err := c.Read(ctx)
	if websocket.CloseStatus(err) != expected {
		t.Fatalf("expected close %v, got %v", expected, err)
	}
}

func requireDetails(t *testing.T, encoded string, expected codes.Code) {
	t.Helper()
	body, err := base64.RawStdEncoding.DecodeString(encoded)
	st := &statuspb.Status{}
	if err != nil || proto.Unmarshal(body, st) != nil || st.GetCode() != int32(expected) || len(st.GetDetails()) != 1 {
		t.Fatalf("expected details for %v, got %v (%v)", expected, st, err)
	}
}

func TestGeneratedUnary(t *testing.T) {
	var authenticated atomic.Bool
	base := start(t, fixture.Service{}, ktbuf.WithAPIGatewayPaths(), ktbuf.WithAllowedOrigins("https://app.example"),
		ktbuf.WithAuthenticator(fixture.Authenticate), ktbuf.WithUnaryInterceptor(
			func(ctx context.Context, req any, info *grpc.UnaryServerInfo, next grpc.UnaryHandler) (any, error) {
				r, ok := ktbuf.RequestFromContext(ctx)
				if ok && r.URL.Query().Get("x") == "a+b" {
					method, valid := grpc.Method(ctx)
					authenticated.Store(valid && method == "/conformance.v1.Conformance/Unary" && method == info.FullMethod)
				}
				return next(ctx, req)
			},
		))
	msg := &pb.AllTypes{FInt32: 21, FString: "héllo 世界", FBytes: []byte{0, 255}}
	resp, body := post(t, base+api+"Unary?x=a%2Bb", encode(t, msg), http.Header{"Origin": {"https://app.example"}})
	requireStatus(t, resp, 200, "0")
	if !bytes.Equal(body, encode(t, msg)) || !authenticated.Load() ||
		resp.Header.Get("Access-Control-Allow-Origin") != "https://app.example" ||
		!strings.Contains(resp.Header.Get("Access-Control-Expose-Headers"), "grpc-status-details-bin") {
		t.Fatalf("unexpected unary result: %x %v", body, resp.Header)
	}
	resp, _ = post(t, base+"/ws_conformance_v1_Conformance_Unary", nil, nil)
	requireStatus(t, resp, 200, "0")
	resp, _ = post(t, base+api+"Unary", []byte{0x80}, nil)
	requireStatus(t, resp, 400, "3")
	resp, _ = post(t, base+api+"Unary", []byte{0x80}, http.Header{"Authorization": {"Bearer reject"}})
	requireStatus(t, resp, 401, "16")
	requireDetails(t, resp.Header.Get("grpc-status-details-bin"), codes.Unauthenticated)
	resp, _ = post(t, base+api+"Unary", encode(t, &pb.AllTypes{FString: "details"}), nil)
	requireStatus(t, resp, 400, "9")
	requireDetails(t, resp.Header.Get("grpc-status-details-bin"), codes.FailedPrecondition)
	resp, _ = post(t, base+api+"Unary", nil, http.Header{"Origin": {"https://other.example"}})
	requireStatus(t, resp, 403, "7")
}

func TestStreamingShapes(t *testing.T) {
	base := start(t, fixture.Service{}, ktbuf.WithAPIGatewayPaths(), ktbuf.WithStreamInterceptor(
		func(impl any, stream grpc.ServerStream, info *grpc.StreamServerInfo, next grpc.StreamHandler) error {
			if method, ok := grpc.Method(stream.Context()); !ok || method != info.FullMethod {
				return status.Error(codes.Internal, "missing method")
			}
			return next(impl, stream)
		},
	))
	body := encode(t, &pb.AllTypes{FInt32: 21})
	for _, protocols := range [][]string{{protocol, detailsProtocol}, nil} {
		conn, ctx := dial(t, base+api+"ServerStream", protocols...)
		wantProtocol := ""
		if len(protocols) != 0 {
			wantProtocol = protocol
		}
		if conn.Subprotocol() != wantProtocol {
			t.Fatalf("negotiated %q, want %q", conn.Subprotocol(), wantProtocol)
		}
		write(t, ctx, conn, websocket.MessageBinary, body)
		for _, expected := range []int32{22, 23, 24} {
			read(t, ctx, conn, expected)
		}
		closeStatus(t, ctx, conn, 1000)
	}
	for _, count := range []int{0, 2} {
		for _, method := range []string{"ClientStream", "Bidi"} {
			conn, ctx := dial(t, base+"/ws_conformance_v1_Conformance_"+method, protocol)
			for range count {
				write(t, ctx, conn, websocket.MessageBinary, body)
			}
			write(t, ctx, conn, websocket.MessageText, []byte("ktbuf.requests.end"))
			if method == "ClientStream" {
				read(t, ctx, conn, int32(count)*21)
			} else {
				for range count {
					read(t, ctx, conn, 21)
				}
			}
			closeStatus(t, ctx, conn, 1000)
		}
	}
}

func TestStreamingErrors(t *testing.T) {
	base := start(t, fixture.Service{}, ktbuf.WithAuthenticator(fixture.Authenticate), ktbuf.WithMaxMessageBytes(32))
	for _, tc := range []struct {
		name      string
		path      string
		protocols []string
		kind      websocket.MessageType
		body      []byte
		code      websocket.StatusCode
		details   codes.Code
	}{
		{"failed precondition", "ServerStream", []string{protocol, detailsProtocol}, websocket.MessageBinary, encode(t, &pb.AllTypes{FString: "details"}), 4009, codes.FailedPrecondition},
		{"legacy detail omission", "ServerStream", nil, websocket.MessageBinary, encode(t, &pb.AllTypes{FString: "details"}), 4009, codes.OK},
		{"connection ticket", "ServerStream?ktbuf-ticket=reject", []string{protocol, detailsProtocol}, 0, nil, 4016, codes.Unauthenticated},
		{"invalid protobuf", "Bidi", []string{protocol}, websocket.MessageBinary, []byte{0x80}, 4003, codes.OK},
		{"oversized request", "Bidi", []string{protocol}, websocket.MessageBinary, make([]byte, 33), 4008, codes.OK},
		{"invalid text", "Bidi", []string{protocol}, websocket.MessageText, []byte("other"), 4003, codes.OK},
		{"legacy half close", "ClientStream", nil, websocket.MessageText, []byte("ktbuf.requests.end"), 4003, codes.OK},
	} {
		t.Run(tc.name, func(t *testing.T) {
			conn, ctx := dial(t, base+api+tc.path, tc.protocols...)
			if tc.kind != 0 {
				write(t, ctx, conn, tc.kind, tc.body)
			}
			if tc.details != codes.OK {
				kind, marker, err := conn.Read(ctx)
				if err != nil || kind != websocket.MessageText || !strings.HasPrefix(string(marker), "ktbuf.status:") {
					t.Fatalf("expected status marker, got %q (%v)", marker, err)
				}
				requireDetails(t, strings.TrimPrefix(string(marker), "ktbuf.status:"), tc.details)
			}
			closeStatus(t, ctx, conn, tc.code)
		})
	}
	resp, _ := post(t, base+api+"Unary", make([]byte, 33), nil)
	requireStatus(t, resp, 429, "8")
	reject := start(t, fixture.Service{}, ktbuf.WithAuthenticator(fixture.Authenticate), ktbuf.WithRejectedStreamingHandshakes())
	_, resp, err := websocket.Dial(t.Context(), reject+api+"Bidi?ktbuf-ticket=reject", nil)
	if err == nil || resp == nil {
		t.Fatalf("expected rejected handshake, got %v (%v)", resp, err)
	}
	requireStatus(t, resp, 401, "16")
	requireDetails(t, resp.Header.Get("grpc-status-details-bin"), codes.Unauthenticated)
}

type cancellationService struct {
	fixture.Service
	started chan struct{}
	done    chan struct{}
}

func (s cancellationService) ServerStream(_ *pb.AllTypes, stream grpc.ServerStreamingServer[pb.AllTypes]) error {
	close(s.started)
	<-stream.Context().Done()
	close(s.done)
	return stream.Context().Err()
}

func TestDisconnectCancelsHandler(t *testing.T) {
	service := cancellationService{started: make(chan struct{}), done: make(chan struct{})}
	base := start(t, service)
	conn, ctx := dial(t, base+api+"ServerStream", protocol)
	write(t, ctx, conn, websocket.MessageBinary, nil)
	select {
	case <-service.started:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	_ = conn.CloseNow()
	select {
	case <-service.done:
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
}

func TestConcurrentUnaryCalls(t *testing.T) {
	base := start(t, fixture.Service{})
	var calls sync.WaitGroup
	for range 16 {
		calls.Go(func() {
			resp, err := http.Post(base+api+"Unary", "application/proto", nil)
			if err != nil {
				t.Error(err)
				return
			}
			resp.Body.Close()
			if resp.StatusCode != http.StatusOK {
				t.Errorf("unexpected status: %s", resp.Status)
			}
		})
	}
	calls.Wait()
}

type duplexService struct{ fixture.Service }

func (duplexService) Bidi(stream grpc.BidiStreamingServer[pb.AllTypes, pb.AllTypes]) error {
	for {
		request, err := stream.Recv()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		if err := stream.Send(request); err != nil {
			return err
		}
	}
}

func TestBidiRespondsBeforeHalfClose(t *testing.T) {
	base := start(t, duplexService{})
	conn, ctx := dial(t, base+api+"Bidi", protocol)
	write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: 1}))
	read(t, ctx, conn, 1)
	write(t, ctx, conn, websocket.MessageBinary, encode(t, &pb.AllTypes{FInt32: 2}))
	read(t, ctx, conn, 2)
	write(t, ctx, conn, websocket.MessageText, []byte("ktbuf.requests.end"))
	closeStatus(t, ctx, conn, 1000)
}

func TestGatewayAliasCollision(t *testing.T) {
	server := ktbuf.NewServer(ktbuf.WithAPIGatewayPaths())
	desc := pb.Conformance_ServiceDesc
	desc.ServiceName = "conformance_v1.Conformance"
	server.RegisterService(&desc, fixture.Service{})
	defer func() {
		if value := recover(); value == nil || !strings.Contains(value.(string), "duplicate route") {
			t.Fatalf("expected gateway alias collision, got %v", value)
		}
	}()
	pb.RegisterConformanceServer(server, fixture.Service{})
}

func TestBrowserOrigin(t *testing.T) {
	base := start(t, fixture.Service{}, ktbuf.WithAllowedOrigins("https://app.example"))
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	const origin = "https://app.example"
	preflight, err := http.NewRequestWithContext(ctx, http.MethodOptions, base+api+"Unary", nil)
	if err != nil {
		t.Fatal(err)
	}
	preflight.Header.Set("Origin", origin)
	preflight.Header.Set("Access-Control-Request-Method", "POST")
	preflight.Header.Set("Access-Control-Request-Headers", "content-type, authorization")
	resp, err := http.DefaultClient.Do(preflight)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 204 || resp.Header.Get("Access-Control-Allow-Origin") != origin ||
		resp.Header.Get("Access-Control-Allow-Headers") != "content-type, authorization" {
		t.Fatalf("unexpected preflight: %v %v", resp.Status, resp.Header)
	}

	headers := http.Header{"Origin": {origin}}
	conn, _, err := websocket.Dial(ctx, base+api+"ServerStream", &websocket.DialOptions{
		Subprotocols: []string{protocol}, HTTPHeader: headers,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	write(t, ctx, conn, websocket.MessageBinary, nil)
	for _, value := range []int32{1, 2, 3} {
		read(t, ctx, conn, value)
	}
	closeStatus(t, ctx, conn, 1000)
}

type largeResponseService struct{ fixture.Service }

func (largeResponseService) Unary(context.Context, *pb.AllTypes) (*pb.AllTypes, error) {
	return &pb.AllTypes{FString: strings.Repeat("x", 40)}, nil
}

func (largeResponseService) ServerStream(_ *pb.AllTypes, stream grpc.ServerStreamingServer[pb.AllTypes]) error {
	return stream.Send(&pb.AllTypes{FString: strings.Repeat("x", 40)})
}

func TestResponseLimit(t *testing.T) {
	base := start(t, largeResponseService{}, ktbuf.WithMaxMessageBytes(32))
	resp, _ := post(t, base+api+"Unary", nil, nil)
	requireStatus(t, resp, 400, "11")
	conn, ctx := dial(t, base+api+"ServerStream", protocol)
	write(t, ctx, conn, websocket.MessageBinary, nil)
	closeStatus(t, ctx, conn, 4011)
}
