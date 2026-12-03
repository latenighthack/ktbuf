#!/usr/bin/env bash
# Link the Kotlin/Native test binary for a Linux target and run it in a Linux container
# with the transport peer started inside. Usage: run-desktop-native-tests.sh <module> <linuxX64|linuxArm64> [test args]
set -euo pipefail
module=${1:?module}; target=${2:?linuxX64|linuxArm64}; shift 2
case "$target" in
  linuxX64) platform=linux/amd64 ;;
  linuxArm64) platform=linux/arm64 ;;
  *) echo "unsupported target $target" >&2; exit 2 ;;
esac
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
./gradlew ":$module:linkDebugTest$(printf %s "${target:0:1}" | tr a-z A-Z)${target:1}" ${GRADLE_ARGS:-}
kexe="$module/build/bin/$target/debugTest/test.kexe"
[ -f "$kexe" ] || { echo "missing $kexe" >&2; exit 2; }
tls=$(mktemp -d); trap 'rm -rf "$tls"' EXIT
"$root/scripts/gen-test-tls.sh" "$tls"
# IMAGE (default Debian) may be a Fedora image: the container installs the test CA with whichever tool the distro has.
docker run --rm --platform "$platform" -v "$root:/work" -v "$tls:/tls:ro" -w "/work" "${IMAGE:-python:3.12-slim-bookworm}" bash -c '
  if command -v update-ca-certificates >/dev/null; then
    mkdir -p /usr/local/share/ca-certificates && cp /tls/ca.pem /usr/local/share/ca-certificates/ktbuf-test.crt && update-ca-certificates >/dev/null
  else
    cp /tls/ca.pem /etc/pki/ca-trust/source/anchors/ktbuf-test.pem && update-ca-trust
  fi
  python3 -u '"$module"'/src/testFixtures/transport_peer.py > /tmp/peer.url &
  python3 -u '"$module"'/src/testFixtures/transport_peer.py --tls /tls/server.pem /tls/server.key > /tmp/tls.url &
  python3 -u '"$module"'/src/testFixtures/transport_peer.py --tls /tls/untrusted.pem /tls/untrusted.key > /tmp/untrusted.url &
  for _ in $(seq 50); do [ -s /tmp/peer.url ] && [ -s /tmp/tls.url ] && [ -s /tmp/untrusted.url ] && break; sleep 0.1; done
  export KTBUF_PEER_URL=$(head -1 /tmp/peer.url) KTBUF_TLS_PEER_URL=$(head -1 /tmp/tls.url) KTBUF_TLS_UNTRUSTED_PEER_URL=$(head -1 /tmp/untrusted.url)
  exec "$@"
' _ "/work/$kexe" "$@"
