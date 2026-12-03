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
docker run --rm --platform "$platform" -v "$root:/work" -w "/work" python:3.12-slim-bookworm bash -c '
  python3 -u '"$module"'/src/testFixtures/transport_peer.py > /tmp/peer.url &
  for _ in $(seq 50); do [ -s /tmp/peer.url ] && break; sleep 0.1; done
  export KTBUF_PEER_URL=$(head -1 /tmp/peer.url)
  exec "$@"
' _ "/work/$kexe" "$@"
