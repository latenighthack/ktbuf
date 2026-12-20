# ktbuf Go server

The ktbuf handler serves existing grpc-go implementations to Kotlin ktbuf clients. Use the standard Go protobuf and gRPC generators with the same service schema that generates your Kotlin client.

## Generate and register a service

Set `go_package` in your proto or use the Go plugins' `M` import mapping. For a schema with `option go_package = "example.com/project/gen";`, generate the bindings from the Go module root.

```sh
go install google.golang.org/protobuf/cmd/protoc-gen-go@v1.36.11
go install google.golang.org/grpc/cmd/protoc-gen-go-grpc@v1.6.1
protoc --go_out=. --go_opt=module=example.com/project \
  --go-grpc_out=. --go-grpc_opt=module=example.com/project greeter.proto
```

Add the ktbuf Go module from the desired repository revision with `go get github.com/latenighthack/ktbuf/go@<revision>`. To test with a local checkout, use `go mod edit -replace github.com/latenighthack/ktbuf/go=/path/to/ktbuf/go` followed by `go mod tidy`.

```go
package main

import (
    "context"
    "log"
    "net/http"

    pb "example.com/project/gen"
    ktbuf "github.com/latenighthack/ktbuf/go"
)

type Greeter struct {
    pb.UnimplementedGreeterServer
}

func (Greeter) SayHello(_ context.Context, req *pb.HelloRequest) (*pb.HelloResponse, error) {
    return &pb.HelloResponse{Message: "Hello " + req.GetName()}, nil
}

func main() {
    server := ktbuf.NewServer()
    pb.RegisterGreeterServer(server, Greeter{})
    log.Fatal(http.ListenAndServe(":8080", server))
}
```

For a runnable example using the shared conformance schema, run `go run ./cmd/conformance -listen 127.0.0.1:8080` from this directory.

## Transport and integration

- Generated service registration installs `/api/{package}.{Service}/{Method}` routes. Unary methods use HTTP POST with a raw protobuf body. All streaming methods use a WebSocket GET upgrade. `WithAPIGatewayPaths()` also registers the flattened `/ws_...` paths for clients using `useApiGateway`.
- `WithAuthenticator` runs before decoding the request or reading stream messages. Read HTTP headers through `metadata.FromIncomingContext`. Use `RequestFromContext` for query parameters, cookies, and connection tickets. The application issues and validates tickets. Keep ticket query strings out of access logs.
- `WithUnaryInterceptor` and `WithStreamInterceptor` accept ordinary grpc-go interceptors. Register the same implementation separately with a native `grpc.Server` to serve native gRPC clients too.
- Configure browser origins with `WithAllowedOrigins`. The handler exposes both ktbuf status headers and handles CORS preflight requests for its routes. WebSocket requests require a server or reverse proxy that supports HTTP/1.1 upgrades.
- Return gRPC status errors, including details attached with `WithDetails`. WebSocket auth failures use a ktbuf close status by default. `WithRejectedStreamingHandshakes()` returns them over HTTP instead. Browser WebSocket APIs hide those HTTP response details.
- The default protobuf message size limit is 16 MiB. Adjust it with `WithMaxMessageBytes`. Each stream buffers up to 64 unread requests and 32 MiB (or the configured message limit, if larger). When that buffer is full the server stops reading the socket until the handler calls `Recv` again, so TCP flow control slows the client down instead of ending the stream. Only a single message over the size limit ends a stream, with `RESOURCE_EXHAUSTED`. While a handler is not reading, a client disconnect is noticed at its next `Recv` or `Send`, or when its context is cancelled. `Send` waits for each response to be written and fails if a single write makes no progress for 30 seconds. See [flow control](../README.md#streaming-calls-over-websockets).
- ktbuf carries RPC status and status details. Native gRPC response headers and trailers have no wire representation here. Setting headers returns `UNIMPLEMENTED`. Stream trailers are ignored.
- See the [ktbuf wire protocol](../README.md#wire-protocol) for status mappings, subprotocol negotiation and request half-close behavior.

Run `go test -race ./...` and `go vet ./...` in this directory. From the repository root, run `scripts/test-go-interop.sh` to test the generated Kotlin client against the Go server.
