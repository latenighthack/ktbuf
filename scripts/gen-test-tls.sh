#!/usr/bin/env bash
# Generate throwaway TLS test material for the transport peer (never committed, never real secrets).
# Usage: gen-test-tls.sh <outdir>
# Writes ca.pem (test CA to install in the system trust store), server.pem/server.key (CA-signed, SAN 127.0.0.1 + localhost)
# and untrusted.pem/untrusted.key (self-signed, NOT signed by the CA: the negative-verification peer).
set -euo pipefail
# Git Bash (MSYS) would rewrite the "/CN=..." subject arguments into Windows paths.
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
log=$(mktemp)
exec 3>&2 2>"$log"
trap 'echo "gen-test-tls failed:" >&3; cat "$log" >&3' ERR
trap 'rm -f "$log"' EXIT
out=${1:?outdir}; mkdir -p "$out"; cd "$out"
cat > ext.cnf <<'CNF'
[leaf]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = serverAuth
subjectAltName = IP:127.0.0.1,DNS:localhost
CNF
openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 30 -subj "/CN=ktbuf test CA" -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"
openssl req -newkey rsa:2048 -nodes -keyout server.key -out server.csr -subj "/CN=localhost"
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out server.pem -days 30 -extfile ext.cnf -extensions leaf
openssl req -x509 -newkey rsa:2048 -nodes -keyout untrusted.key -out untrusted.pem -days 30 -subj "/CN=localhost" -addext "subjectAltName=IP:127.0.0.1,DNS:localhost"
rm -f server.csr ca.srl
