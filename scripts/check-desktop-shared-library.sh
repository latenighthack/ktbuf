#!/usr/bin/env bash
# Build ktbuf's Linux transport as a Kotlin/Native SHARED library, then in a Linux container: list its exported dynamic symbols
# (no OpenSSL/libcurl symbols should leak, they would clash with a host such as Qt that loads the system OpenSSL) and load it
# from a C host that has already loaded and used the system libssl.so.3. Runs a plain ws:// stream first, then an HTTPS unary
# call and a WSS stream against the TLS peer, with the test CA in the system store.
# Usage: check-desktop-shared-library.sh <linuxX64|linuxArm64> [image]   (image needs python3, openssl, gcc, binutils, libssl-dev)
# The library is linked with -Wl,--exclude-libs,ALL (the recommended setting) and the script fails if any OpenSSL/libcurl symbol is
# still exported. GRADLE_ARGS='-PktbufSharedLinkerOpts=none' builds without it, to observe the leak (the check then fails).
set -euo pipefail
target=${1:?linuxX64|linuxArm64}; image=${2:-ubuntu:24.04}
case "$target" in
  linuxX64) platform=linux/amd64 ;;
  linuxArm64) platform=linux/arm64 ;;
  *) echo "unsupported target $target" >&2; exit 2 ;;
esac
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
./gradlew ":desktop-shared-check:linkReleaseShared$(printf %s "${target:0:1}" | tr a-z A-Z)${target:1}" ${GRADLE_ARGS:-}
lib="desktop-shared-check/build/bin/$target/releaseShared/libktbufcheck.so"
[ -f "$lib" ] || { echo "missing $lib" >&2; exit 2; }
tls=$(mktemp -d); trap 'rm -rf "$tls"' EXIT
"$root/scripts/gen-test-tls.sh" "$tls"
docker run --rm --platform "$platform" -v "$root:/work:ro" -v "$tls:/tls:ro" "$image" bash -c '
  set -e
  if command -v update-ca-certificates >/dev/null; then
    mkdir -p /usr/local/share/ca-certificates && cp /tls/ca.pem /usr/local/share/ca-certificates/ktbuf-test.crt && update-ca-certificates >/dev/null
  else
    cp /tls/ca.pem /etc/pki/ca-trust/source/anchors/ktbuf-test.pem && update-ca-trust
  fi
  lib=/work/'"$lib"'
  echo "== exported dynamic symbols (nm -D --defined-only)"
  nm -D --defined-only "$lib" | awk "{print \$3}" | sort > /tmp/exports.txt
  wc -l < /tmp/exports.txt | sed "s/^/total exported: /"
  leaked=$(grep -cE "^(SSL_|TLS_|OPENSSL_|OSSL_|ERR_|EVP_|BIO_|X509|CRYPTO_|RAND_|curl_|Curl_|ASN1_|OCSP_|PEM_|RSA_|EC_|DH_|ENGINE_|CONF_|OBJ_)" /tmp/exports.txt || true)
  echo "exported OpenSSL/libcurl symbols: $leaked"
  grep -E "^(SSL_|TLS_|OPENSSL_|OSSL_|ERR_|EVP_|BIO_|X509|CRYPTO_|RAND_|curl_|Curl_)" /tmp/exports.txt | head -8 || true
  if [ "$leaked" != 0 ] || [ "$(wc -l < /tmp/exports.txt)" -gt 50 ]; then echo "FAIL: OpenSSL/libcurl symbols are exported" >&2; fail=1; fi
  echo "all exports:"; head -30 /tmp/exports.txt
  echo "NEEDED:"; readelf -d "$lib" | grep NEEDED
  gcc -o /tmp/host /work/desktop-shared-check/host.c -ldl
  python3 -u /work/rpc/src/testFixtures/transport_peer.py > /tmp/peer.url &
  python3 -u /work/rpc/src/testFixtures/transport_peer.py --tls /tls/server.pem /tls/server.key > /tmp/tls.url &
  for _ in $(seq 50); do [ -s /tmp/peer.url ] && [ -s /tmp/tls.url ] && break; sleep 0.1; done
  echo "== host"
  /tmp/host "$lib" "$(head -1 /tmp/peer.url)" "$(head -1 /tmp/tls.url)" || fail=1
  exit ${fail:-0}
'
