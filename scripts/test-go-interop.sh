#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
fixture_dir="$(mktemp -d)"
fixture_binary="$fixture_dir/ktbuf-go-conformance"
cleanup() {
    if [[ -f "$fixture_binary" ]]; then
        rm -- "$fixture_binary"
    fi
    rmdir -- "$fixture_dir"
}
trap cleanup EXIT
(cd go && go build -o "$fixture_binary" ./cmd/conformance)
KTBUF_GO_CONFORMANCE="$fixture_binary" ./gradlew :server:test "$@"
