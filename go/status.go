package ktbuf

import (
	"context"
	"encoding/base64"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"unicode/utf8"

	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"
)

const (
	statusDetailsHeader   = "grpc-status-details-bin"
	statusDetailsProtocol = "ktbuf.status-details.v1"
	statusMarkerPrefix    = "ktbuf.status:"
	maxStatusHeader       = 8 << 10
	maxStatusMarker       = 16 << 10
)

var internalError = status.Error(codes.Internal, "Internal server error")

func recoverCall(call func() error) (err error) {
	defer func() {
		if recover() != nil {
			err = internalError
		}
	}()
	return call()
}

func rpcStatus(err error) *status.Status {
	switch {
	case err == nil:
		return status.New(codes.OK, "")
	case errors.Is(err, context.Canceled), errors.Is(err, context.DeadlineExceeded):
		return status.FromContextError(err)
	}
	if st, ok := status.FromError(err); ok && st.Code() > codes.OK && st.Code() <= codes.Unauthenticated {
		return st
	}
	return status.Convert(internalError)
}

// In numeric gRPC code order, matching Codes.toHttpCode() in the Kotlin runtime.
var httpCodes = [...]int{200, 499, 500, 400, 504, 404, 409, 403, 429, 400, 409, 400, 501, 500, 503, 500, 401}

func encodedDetails(st *status.Status, limit int) string {
	message := st.Proto()
	if len(message.GetDetails()) == 0 || base64.RawStdEncoding.EncodedLen(proto.Size(message)) > limit {
		return ""
	}
	body, err := proto.Marshal(message)
	if err != nil {
		return ""
	}
	return base64.RawStdEncoding.EncodeToString(body)
}

func exposeStatus(header http.Header) {
	header.Add("Access-Control-Expose-Headers", "grpc-status, "+statusDetailsHeader)
}

func writeStatus(w http.ResponseWriter, st *status.Status) {
	w.Header().Set("grpc-status", strconv.Itoa(int(st.Code())))
	if value := encodedDetails(st, maxStatusHeader); value != "" {
		w.Header().Set(statusDetailsHeader, value)
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(httpCodes[st.Code()])
	_, _ = w.Write([]byte(st.Message()))
}

func closeReason(message string) string {
	message = strings.ToValidUTF8(message, "\uFFFD")
	if len(message) <= 123 {
		return message
	}
	end := 123
	for !utf8.RuneStart(message[end]) {
		end--
	}
	return message[:end]
}

type methodContext string

func (m methodContext) Method() string             { return string(m) }
func (methodContext) SetHeader(metadata.MD) error  { return responseMetadataError }
func (methodContext) SendHeader(metadata.MD) error { return responseMetadataError }
func (methodContext) SetTrailer(metadata.MD) error { return responseMetadataError }

var responseMetadataError = status.Error(codes.Unimplemented, "ktbuf does not carry gRPC response metadata")
