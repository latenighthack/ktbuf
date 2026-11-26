# Golden generators

The test suite pins ktbuf's output against **canonical protobuf wire format**. The
constants those tests compare with are generated here, by the reference protobuf
implementation — never by ktbuf itself.

That independence is the point. An encoder and decoder that are wrong in mirrored ways
round-trip perfectly, so a round-trip-only test proves nothing about interoperability.
Comparing against bytes a different implementation produced does.

## Scripts

| Script | Generates | Consumed by |
| --- | --- | --- |
| `generate_goldens.py` | `library/src/commonTest/kotlin/com/latenighthack/ktbuf/WireGoldens.kt` | the low-level `ProtobufWriter`/`ProtobufReader` tests |
| `generate_conformance_goldens.py` | `conformance/src/commonTest/kotlin/com/latenighthack/ktbuf/conformance/ConformanceGoldens.kt` | the generated-message tests in `:conformance` |
| `go-goldens/` (`generate.sh`) | `conformance/.../conformance/DeterministicGoldens.kt` (from `deterministic.proto`) and `library/.../StatusGoldens.kt` (`google.rpc.Status`/`ErrorInfo`, incl. `grpc-status-details-bin` base64) | deterministic map-ordering, unknown-field and Status/error-details tests |
| `protovalidate-goldens/` (`generate.sh`) | `conformance/.../conformance/ValidationGoldens.kt` (from `validation.proto`): per case the Go-serialized bytes and the sorted `(fieldPath, ruleId)` violations from `buf.build/go/protovalidate` at a fixed "now" | `ValidationConformanceTests` in `:conformance` (generated `validate()` vs Go protovalidate) |

`generate_goldens.py` composes fields with `google.protobuf.internal.encoder`
primitives. `generate_conformance_goldens.py` compiles `conformance.proto` with
protoc's Python backend and serializes real message objects, then re-parses every
golden as a self-check.

`go-goldens` is a separate Go module (own `go.mod`/`go.sum`). It marshals with Go's
`google.golang.org/protobuf` using `proto.MarshalOptions{Deterministic: true}`, using
checked-in generated code in `go-goldens/internal/pb` and `genproto` for Status and
ErrorInfo. Every golden is re-parsed and compared with `proto.Equal` as a self-check, and
the output is byte-stable across runs.

## Requirements

```sh
pip install protobuf
brew install protobuf          # provides protoc
brew install go                # go-goldens (Go 1.26+; modules are fetched on first run)
```

## Regenerating

Run after changing `conformance.proto` or adding fixtures:

```sh
python3 tools/generate_goldens.py
python3 tools/generate_conformance_goldens.py
tools/go-goldens/generate.sh   # set PROTOC=/path/to/protoc if protoc is not on PATH
```

Both files carry a "GENERATED — do not edit by hand" header. Review the diff: a golden
that changes unexpectedly means the wire format moved, which is exactly the signal
these tests exist to raise.

## A note on the `KtbufOrder` goldens

protoc-gen-kt writes a message's `oneof` block before its regular fields, so a
`OneOfHolder` with `lead` set serializes out of field-number order. Field order is not
significant in protobuf and the reference runtime parses those bytes back correctly
(verified during generation), but the output is not byte-identical to what the
reference serializer emits. The `*KtbufOrder` constants capture ktbuf's actual output
for the encode direction; the plain constants capture canonical bytes for the decode
direction.

## protovalidate-goldens

Run `PROTOC=/path/to/protoc tools/protovalidate-goldens/generate.sh` after changing `validation.proto` or
`cases.go`. The fixtures in `cases.go` are written as field maps (`M{...}`) and applied by reflection; every case
the author marks valid is asserted to produce no Go violations, everything else is whatever Go reports.
`internal/pb` is generated (checked in) from `validation.proto`; `buf/validate/validate.proto` is the vendored copy
in `conformance/src/protoInclude` and maps to the official Go package `buf.build/gen/go/bufbuild/protovalidate`.
