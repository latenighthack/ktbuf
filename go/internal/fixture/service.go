// Package fixture implements the generated service used for interop tests.
package fixture

import (
	"context"
	"errors"
	"io"
	"time"

	ktbuf "github.com/latenighthack/ktbuf/go"
	pb "github.com/latenighthack/ktbuf/go/internal/conformance"
	"google.golang.org/genproto/googleapis/rpc/errdetails"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

type Service struct {
	pb.UnimplementedConformanceServer
}

func statusWithDetails(code codes.Code, message string) error {
	st, err := status.New(code, message).WithDetails(&errdetails.ErrorInfo{
		Reason: "GO_CONFORMANCE", Domain: "ktbuf.test",
	})
	if err != nil {
		return err
	}
	return st.Err()
}

func Authenticate(ctx context.Context) (context.Context, error) {
	md, _ := metadata.FromIncomingContext(ctx)
	request, _ := ktbuf.RequestFromContext(ctx)
	if len(md.Get("authorization")) > 0 && md.Get("authorization")[0] == "Bearer reject" ||
		request.URL.Query().Get("ktbuf-ticket") == "reject" {
		return ctx, statusWithDetails(codes.Unauthenticated, "Rejected credentials")
	}
	return ctx, nil
}

func (Service) Unary(ctx context.Context, request *pb.AllTypes) (*pb.AllTypes, error) {
	if request.GetFString() == "details" {
		return nil, statusWithDetails(codes.FailedPrecondition, "Go status details")
	}
	return request, nil
}

func (Service) ServerStream(request *pb.AllTypes, stream grpc.ServerStreamingServer[pb.AllTypes]) error {
	if request.GetFString() == "details" {
		return statusWithDetails(codes.FailedPrecondition, "Go status details")
	}
	if request.GetFString() == "burst" {
		// Flow-control fixture: FInt32 responses numbered from 1, written as fast as the client accepts them.
		for i := int32(1); i <= request.GetFInt32(); i++ {
			if err := stream.Send(&pb.AllTypes{FInt32: i, FBytes: request.GetFBytes()}); err != nil {
				return err
			}
		}
		return nil
	}
	for i := int32(1); i <= 3; i++ {
		if err := stream.Send(&pb.AllTypes{FInt32: request.GetFInt32() + i}); err != nil {
			return err
		}
	}
	return nil
}

func (Service) ClientStream(stream grpc.ClientStreamingServer[pb.AllTypes, pb.AllTypes]) error {
	var sum, count int32
	for {
		request, err := stream.Recv()
		if errors.Is(err, io.EOF) {
			return stream.SendAndClose(&pb.AllTypes{FInt32: sum})
		}
		if err != nil {
			return err
		}
		count++
		sum += request.GetFInt32()
		if request.GetFString() == "slow" {
			// Flow-control fixture: requests numbered from 1, consumed slower than the client sends them.
			if request.GetFInt32() != count {
				return status.Errorf(codes.DataLoss, "request %d arrived as %d", count, request.GetFInt32())
			}
			if count%16 == 0 {
				time.Sleep(time.Millisecond)
			}
		}
	}
}

func (Service) Bidi(stream grpc.BidiStreamingServer[pb.AllTypes, pb.AllTypes]) error {
	var requests []*pb.AllTypes
	for {
		request, err := stream.Recv()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return err
		}
		requests = append(requests, request)
	}
	// Responses begin only after the half-close.
	for _, request := range requests {
		if err := stream.Send(request); err != nil {
			return err
		}
	}
	return nil
}
