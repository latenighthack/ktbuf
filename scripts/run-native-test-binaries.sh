#!/usr/bin/env bash
# Run prebuilt Kotlin/Native Linux test binaries against the transport peers (plain, CA-trusted TLS, untrusted TLS).
# Usage: run-native-test-binaries.sh <test.kexe>... [-- <test args>]
# Env: TLS_DIR (existing gen-test-tls.sh output; generated when unset), RESULTS_DIR (per-module logs, default native-test-results).
# Installs the test CA into the system trust store (needs root or sudo). Exits non-zero if any binary fails.
set -uo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
kexes=(); while [ $# -gt 0 ] && [ "$1" != -- ]; do kexes+=("$1"); shift; done; [ "${1:-}" = -- ] && shift
[ ${#kexes[@]} -gt 0 ] || { echo "usage: $0 <test.kexe>... [-- args]" >&2; exit 2; }
work=$(mktemp -d); trap 'kill $(jobs -p) 2>/dev/null; rm -rf "$work"' EXIT
tls=${TLS_DIR:-$work/tls}; [ -n "${TLS_DIR:-}" ] || "$root/scripts/gen-test-tls.sh" "$tls" || exit 2
results=${RESULTS_DIR:-native-test-results}; mkdir -p "$results"
as_root=(); [ "$(id -u)" = 0 ] || as_root=(sudo)
if command -v update-ca-certificates >/dev/null; then
  "${as_root[@]}" mkdir -p /usr/local/share/ca-certificates
  "${as_root[@]}" cp "$tls/ca.pem" /usr/local/share/ca-certificates/ktbuf-test.crt && "${as_root[@]}" update-ca-certificates >/dev/null || exit 2
else
  "${as_root[@]}" cp "$tls/ca.pem" /etc/pki/ca-trust/source/anchors/ktbuf-test.pem && "${as_root[@]}" update-ca-trust || exit 2
fi
peer="$root/rpc/src/testFixtures/transport_peer.py"
python3 -u "$peer" > "$work/peer.url" &
python3 -u "$peer" --tls "$tls/server.pem" "$tls/server.key" > "$work/tls.url" &
python3 -u "$peer" --tls "$tls/untrusted.pem" "$tls/untrusted.key" > "$work/untrusted.url" &
for _ in $(seq 100); do [ -s "$work/peer.url" ] && [ -s "$work/tls.url" ] && [ -s "$work/untrusted.url" ] && break; sleep 0.1; done
export KTBUF_PEER_URL=$(head -1 "$work/peer.url") KTBUF_TLS_PEER_URL=$(head -1 "$work/tls.url") KTBUF_TLS_UNTRUSTED_PEER_URL=$(head -1 "$work/untrusted.url")
[ -n "$KTBUF_PEER_URL" ] && [ -n "$KTBUF_TLS_PEER_URL" ] && [ -n "$KTBUF_TLS_UNTRUSTED_PEER_URL" ] || { echo "transport peers failed to start" >&2; exit 2; }
failed=0
for kexe in "${kexes[@]}"; do
  name=$(basename "${kexe%%/build/*}")
  echo "== $name: $kexe"
  "$kexe" "$@" 2>&1 | tee "$results/$name.txt"
  status=${PIPESTATUS[0]}
  [ "$status" -eq 0 ] || { echo "== $name FAILED (exit $status)" >&2; failed=1; }
done
exit $failed
