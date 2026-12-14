#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

mkdir -p go/internal/conformance
import_path=github.com/latenighthack/ktbuf/go/internal/conformance
protoc -Iconformance/src/commonMain/proto \
  --go_out=go/internal/conformance --go_opt=paths=source_relative --go_opt="Mconformance.proto=$import_path" \
  --go-grpc_out=go/internal/conformance --go-grpc_opt=paths=source_relative --go-grpc_opt="Mconformance.proto=$import_path" \
  conformance.proto
