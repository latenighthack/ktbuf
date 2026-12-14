// Command conformance serves the shared fixture for the Kotlin interop tests.
package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"time"

	ktbuf "github.com/latenighthack/ktbuf/go"
	pb "github.com/latenighthack/ktbuf/go/internal/conformance"
	"github.com/latenighthack/ktbuf/go/internal/fixture"
)

func main() {
	addr := flag.String("listen", "127.0.0.1:0", "HTTP listen address")
	flag.Parse()
	listener, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatal(err)
	}
	handler := ktbuf.NewServer(ktbuf.WithAPIGatewayPaths(), ktbuf.WithAuthenticator(fixture.Authenticate))
	pb.RegisterConformanceServer(handler, fixture.Service{})
	server := &http.Server{Handler: handler, ReadHeaderTimeout: 5 * time.Second}
	fmt.Printf("http://%s\n", listener.Addr())
	log.Fatal(server.Serve(listener))
}
