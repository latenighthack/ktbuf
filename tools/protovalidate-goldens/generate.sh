#!/usr/bin/env bash
# Regenerates internal/pb from conformance validation.proto, runs Go protovalidate over the
# checked-in case list (cases.go) and writes ValidationGoldens.kt.
# Requires: go, protoc (override with PROTOC=/path/to/protoc), network on first run for modules.
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../.. && pwd)"
PROTOC="${PROTOC:-protoc}"
GOBIN_DIR="$(mktemp -d)"
trap 'rm -rf "$GOBIN_DIR"' EXIT
# protoc-gen-go is built from the version pinned in go.mod.
GOBIN="$GOBIN_DIR" go install google.golang.org/protobuf/cmd/protoc-gen-go
rm -f internal/pb/*.pb.go
mkdir -p internal/pb
# google/protobuf/*.proto come from protoc's own include directory (well-known types map to
# google.golang.org/protobuf/types/known); buf/validate/validate.proto is the vendored include
# and maps to the official generated Go package that protovalidate itself uses.
PATH="$GOBIN_DIR:$PATH" "$PROTOC" \
  -I "$ROOT/conformance/src/commonMain/proto" \
  -I "$ROOT/conformance/src/protoInclude" \
  --go_out=internal/pb --go_opt=paths=source_relative \
  --go_opt=Mvalidation.proto=ktbuf.local/protovalidate-goldens/internal/pb \
  --go_opt=Mbuf/validate/validate.proto=buf.build/gen/go/bufbuild/protovalidate/protocolbuffers/go/buf/validate \
  "$ROOT/conformance/src/commonMain/proto/validation.proto"
go run . -root "$ROOT"
