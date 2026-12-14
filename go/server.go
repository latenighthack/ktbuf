// Package ktbuf serves generated grpc-go services using the ktbuf wire protocol.
package ktbuf

import (
	"context"
	"io"
	"net/http"
	"net/url"
	"reflect"
	"strings"
	"sync"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"
)

const defaultMaxMessageBytes = 16 << 20

// Option configures a Server.
type Option func(*Server)

// WithAPIGatewayPaths adds the flattened /ws_ aliases to both transports.
func WithAPIGatewayPaths() Option { return func(s *Server) { s.gateway = true } }

// WithMaxMessageBytes sets the maximum size of each incoming and outgoing protobuf message.
func WithMaxMessageBytes(n int) Option {
	return func(s *Server) {
		if n <= 0 || n == int(^uint(0)>>1) {
			panic("ktbuf: invalid message size limit")
		}
		s.maxMessageBytes = n
	}
}

// WithUnaryInterceptor sets the interceptor invoked by generated unary handlers.
func WithUnaryInterceptor(interceptor grpc.UnaryServerInterceptor) Option {
	return func(s *Server) { s.unaryInterceptor = interceptor }
}

// WithStreamInterceptor sets the interceptor invoked for streaming handlers.
func WithStreamInterceptor(interceptor grpc.StreamServerInterceptor) Option {
	return func(s *Server) { s.streamInterceptor = interceptor }
}

// WithAuthenticator installs a pre-decode hook for HTTP calls and WebSocket
// upgrades. The returned context is passed to the service. Use status errors
// to report authentication failures. Preserve cancellation when deriving a context.
func WithAuthenticator(auth func(context.Context) (context.Context, error)) Option {
	return func(s *Server) { s.authenticate = auth }
}

// WithRejectedStreamingHandshakes returns authentication status errors as HTTP
// responses. By default the upgrade succeeds and the socket carries the error,
// allowing browser clients to read the status.
func WithRejectedStreamingHandshakes() Option {
	return func(s *Server) { s.rejectHandshakes = true }
}

// WithAllowedOrigins enables credentialed CORS and WebSocket upgrades for the
// listed browser origins, such as https://app.example.com. Same-origin requests
// and requests without Origin are allowed by default.
func WithAllowedOrigins(origins ...string) Option {
	origins = append([]string(nil), origins...)
	return func(s *Server) { s.origins = origins }
}

type route struct {
	impl   any
	method string
	unary  grpc.MethodHandler
	stream *grpc.StreamDesc
}

// Server is an HTTP handler and a registrar for generated grpc-go services.
// Construct it with NewServer and register services before serving requests.
type Server struct {
	mu                sync.RWMutex
	started           bool
	services          map[string]bool
	routes            map[string]route
	maxMessageBytes   int
	gateway           bool
	unaryInterceptor  grpc.UnaryServerInterceptor
	streamInterceptor grpc.StreamServerInterceptor
	authenticate      func(context.Context) (context.Context, error)
	rejectHandshakes  bool
	origins           []string
}

var (
	_ grpc.ServiceRegistrar = (*Server)(nil)
	_ http.Handler          = (*Server)(nil)
)

// NewServer creates a registrar and HTTP handler.
func NewServer(options ...Option) *Server {
	s := &Server{
		services:        make(map[string]bool),
		routes:          make(map[string]route),
		maxMessageBytes: defaultMaxMessageBytes,
	}
	for _, option := range options {
		option(s)
	}
	return s
}

// RegisterService is called by generated Register*Server functions. Invalid,
// duplicate, or ambiguous registrations panic before the service is installed.
func (s *Server) RegisterService(desc *grpc.ServiceDesc, impl any) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.started {
		panic("ktbuf: cannot register services after serving starts")
	}
	if impl == nil || !reflect.TypeOf(impl).Implements(reflect.TypeOf(desc.HandlerType).Elem()) {
		panic("ktbuf: implementation does not satisfy " + desc.ServiceName)
	}
	if s.services[desc.ServiceName] {
		panic("ktbuf: duplicate service " + desc.ServiceName)
	}
	pending := make(map[string]route)
	pkg, service := "", desc.ServiceName
	if last := strings.LastIndexByte(desc.ServiceName, '.'); last >= 0 {
		pkg, service = desc.ServiceName[:last], desc.ServiceName[last+1:]
	}
	add := func(path string, r route) {
		if _, exists := s.routes[path]; exists {
			panic("ktbuf: duplicate route " + path)
		}
		if _, exists := pending[path]; exists {
			panic("ktbuf: duplicate route " + path)
		}
		pending[path] = r
	}
	register := func(name string, r route) {
		r.impl = impl
		r.method = "/" + desc.ServiceName + "/" + name
		add("/api/"+pkg+"."+service+"/"+name, r)
		if s.gateway {
			add("/ws_"+strings.ReplaceAll(pkg, ".", "_")+"_"+service+"_"+name, r)
		}
	}
	for _, method := range desc.Methods {
		register(method.MethodName, route{unary: method.Handler})
	}
	for _, stream := range desc.Streams {
		register(stream.StreamName, route{stream: &stream})
	}
	for path, r := range pending {
		s.routes[path] = r
	}
	s.services[desc.ServiceName] = true
}

type requestKey struct{}

// RequestFromContext returns the original HTTP request for a ktbuf call.
// Treat the request as read-only and leave its body to the transport.
func RequestFromContext(ctx context.Context) (*http.Request, bool) {
	request, ok := ctx.Value(requestKey{}).(*http.Request)
	return request, ok
}

func callContext(r *http.Request, method string) context.Context {
	ctx := context.WithValue(r.Context(), requestKey{}, r)
	// grpc metadata lookups expect lowercase keys. Rebuild it with MD.Append,
	// which normalizes HTTP's canonical header spellings.
	md := metadata.MD{}
	for key, values := range r.Header {
		md.Append(key, values...)
	}
	return grpc.NewContextWithServerTransportStream(metadata.NewIncomingContext(ctx, md), methodContext(method))
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mu.RLock()
	if !s.started {
		s.mu.RUnlock()
		s.mu.Lock()
		s.started = true
		s.mu.Unlock()
		s.mu.RLock()
	}
	call, found := s.routes[r.URL.Path]
	s.mu.RUnlock()
	if !found {
		http.NotFound(w, r)
		return
	}

	exposeStatus(w.Header())
	method := http.MethodPost
	if call.stream != nil {
		method = http.MethodGet
	}
	if !s.allowOrigin(w, r) {
		writeStatus(w, status.New(codes.PermissionDenied, "Origin is not allowed"))
		return
	}
	if r.Method == http.MethodOptions && r.Header.Get("Access-Control-Request-Method") == method {
		w.Header().Set("Access-Control-Allow-Methods", method)
		if headers := r.Header.Get("Access-Control-Request-Headers"); headers != "" {
			w.Header().Add("Vary", "Access-Control-Request-Headers")
			w.Header().Set("Access-Control-Allow-Headers", headers)
		}
		w.WriteHeader(http.StatusNoContent)
		return
	}
	if r.Method != method {
		w.Header().Set("Allow", method)
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}

	ctx := callContext(r, call.method)
	if call.stream != nil {
		s.serveStream(w, r, ctx, call)
		return
	}
	s.serveUnary(w, r, ctx, call)
}

func (s *Server) allowOrigin(w http.ResponseWriter, r *http.Request) bool {
	w.Header().Add("Vary", "Origin")
	origin := r.Header.Get("Origin")
	if origin == "" {
		return true
	}
	for _, allowed := range s.origins {
		if origin == allowed {
			w.Header().Set("Access-Control-Allow-Origin", origin)
			w.Header().Set("Access-Control-Allow-Credentials", "true")
			return true
		}
	}
	scheme := "http"
	if r.TLS != nil {
		scheme = "https"
	}
	parsed, err := url.Parse(origin)
	return err == nil && parsed.Scheme == scheme &&
		strings.EqualFold(parsed.Host, r.Host) && parsed.User == nil && parsed.Path == "" &&
		parsed.RawQuery == "" && parsed.Fragment == ""
}

func (s *Server) authorize(ctx context.Context) (context.Context, error) {
	if s.authenticate == nil {
		return ctx, nil
	}
	return s.authenticate(ctx)
}

func (s *Server) serveUnary(w http.ResponseWriter, r *http.Request, ctx context.Context, call route) {
	var response []byte
	err := recoverCall(func() error {
		ctx, err := s.authorize(ctx)
		if err != nil {
			return err
		}
		body, err := readMessage(r.Body, s.maxMessageBytes)
		if err != nil {
			return err
		}
		reply, err := call.unary(call.impl, ctx, func(dst any) error {
			return decodeMessage(body, dst)
		}, s.unaryInterceptor)
		if err != nil {
			return err
		}
		response, err = encodeMessage(reply, s.maxMessageBytes)
		return err
	})
	if err != nil {
		writeStatus(w, rpcStatus(err))
		return
	}
	w.Header().Set("Content-Type", "application/proto")
	w.Header().Set("grpc-status", "0")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(response)
}

func readMessage(reader io.Reader, limit int) ([]byte, error) {
	body, err := io.ReadAll(io.LimitReader(reader, int64(limit)+1))
	if len(body) > limit {
		return nil, status.Error(codes.ResourceExhausted, "Request exceeds byte limit")
	}
	if err != nil {
		return nil, status.Error(codes.InvalidArgument, "Cannot read RPC request")
	}
	return body, nil
}

func decodeMessage(body []byte, dst any) error {
	message, ok := dst.(proto.Message)
	if !ok {
		return internalError
	}
	if err := (proto.UnmarshalOptions{RecursionLimit: 64}).Unmarshal(body, message); err != nil {
		return status.Error(codes.InvalidArgument, "Malformed protobuf request")
	}
	return nil
}

func encodeMessage(src any, limit int) ([]byte, error) {
	message, ok := src.(proto.Message)
	if !ok {
		return nil, internalError
	}
	if proto.Size(message) > limit {
		return nil, status.Error(codes.OutOfRange, "Response exceeds byte limit")
	}
	body, err := proto.Marshal(message)
	if err != nil {
		return nil, internalError
	}
	return body, nil
}
