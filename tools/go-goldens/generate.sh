#!/usr/bin/env bash
# Regenerates internal/pb from deterministic.proto and runs the golden generator.
# Requires: go, protoc (override with PROTOC=/path/to/protoc).
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(cd ../.. && pwd)"
PROTOC="${PROTOC:-protoc}"
GOBIN_DIR="$(mktemp -d)"
trap 'rm -rf "$GOBIN_DIR"' EXIT
# protoc-gen-go is built from the version pinned in go.mod.
GOBIN="$GOBIN_DIR" go install google.golang.org/protobuf/cmd/protoc-gen-go
mkdir -p internal/pb
rm -f internal/pb/*.pb.go
PATH="$GOBIN_DIR:$PATH" "$PROTOC" \
  -I "$ROOT/conformance/src/commonTest/proto" \
  --go_out=internal/pb --go_opt=paths=source_relative \
  --go_opt=Mdeterministic.proto=ktbuf.local/go-goldens/internal/pb \
  "$ROOT/conformance/src/commonTest/proto/deterministic.proto"
go run . -root "$ROOT"
