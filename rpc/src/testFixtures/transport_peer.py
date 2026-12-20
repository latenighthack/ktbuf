"""Loopback HTTP/WebSocket peer for actual JavaScript and Foundation regressions."""
import base64
import hashlib
import select
import socket
import ssl
import sys
import struct
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs

cancelled = set()
started = set()
handshakes = {}
handshake_queries = {}
handshake_paths = {}
lock = threading.Lock()
PROTOCOL = "ktbuf.stream.v1"
END = "ktbuf.requests.end"
CAPABILITY = "ktbuf.status-details.v1"
MARKER = "ktbuf.status:"
# StatusGoldens.ErrorInfoAlone / StatusWithErrorInfoBase64Unpadded (from Go).
ERROR_INFO = bytes.fromhex("0a0e4f574e45525f4d49534d41544348120e6261736b65742e6578616d706c651a060a01611201311a060a0162120132")
GOLDEN_UNPADDED = "CAkSDm93bmVyIG1pc21hdGNoGlwKKHR5cGUuZ29vZ2xlYXBpcy5jb20vZ29vZ2xlLnJwYy5FcnJvckluZm8SMAoOT1dORVJfTUlTTUFUQ0gSDmJhc2tldC5leGFtcGxlGgYKAWESATEaBgoBYhIBMg"

def varint(value):
    out = b""
    while value > 0x7f:
        out += bytes([value & 0x7f | 0x80]); value >>= 7
    return out + bytes([value])

def status_details(code):
    """google.rpc.Status(code, "owner mismatch", [Any(ErrorInfo)]), unpadded base64; for code 9 identical to the Go golden."""
    any_bytes = b"\x0a" + varint(len(b"type.googleapis.com/google.rpc.ErrorInfo")) + b"type.googleapis.com/google.rpc.ErrorInfo" + b"\x12" + varint(len(ERROR_INFO)) + ERROR_INFO
    message = b"owner mismatch"
    status = b"\x08" + varint(code) + b"\x12" + varint(len(message)) + message + b"\x1a" + varint(len(any_bytes)) + any_bytes
    return base64.b64encode(status).decode().rstrip("=")

assert status_details(9) == GOLDEN_UNPADDED

class Peer(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *_): pass
    def cors(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "authorization, content-type, x-caller")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Expose-Headers", "grpc-status, x-colon, x-repeat, x-empty, grpc-status-details-bin")
    def reply(self, code, body=b"", headers=()):
        self.send_response(code)
        self.cors()
        self.send_header("Content-Length", str(len(body)))
        for name, value in headers: self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)
    def do_OPTIONS(self): self.reply(204)
    def do_POST(self): self.handle_http()
    def do_GET(self):
        if self.headers.get("Upgrade", "").lower() == "websocket": self.websocket()
        else: self.handle_http()
    def handle_http(self):
        parsed = urlsplit(self.path)
        identifier = parse_qs(parsed.query).get("id", [""])[0]
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        try:
            if parsed.path.endswith("/started"):
                with lock: result = identifier in started
                self.reply(200, str(result).lower().encode())
            elif parsed.path.endswith("/cancelled"):
                with lock: result = identifier in cancelled
                self.reply(200, str(result).lower().encode())
            elif parsed.path.endswith("/handshake"):
                with lock: result = handshakes.get(identifier, "")
                self.reply(200, result.encode())
            elif parsed.path.endswith("/handshakepath"):
                with lock: result = handshake_paths.get(identifier, "")
                self.reply(200, result.encode())
            elif parsed.path.endswith("/handshakequery"):
                with lock: result = handshake_queries.get(identifier, "")
                self.reply(200, result.encode())
            elif parsed.path.endswith("/Hang"):
                with lock: started.add(identifier)
                deadline = time.monotonic() + 3
                while time.monotonic() < deadline:
                    readable, _, _ = select.select([self.connection], [], [], 0.03)
                    if readable and not self.connection.recv(1, socket.MSG_PEEK):
                        with lock: cancelled.add(identifier)
                        self.close_connection = True
                        return
                self.reply(200, body)
            elif parsed.path.endswith("/Truncated"):
                # Declares 100 bytes, sends 10 and closes: a transfer cut short.
                self.send_response(200)
                self.send_header("Content-Length", "100")
                self.end_headers()
                self.wfile.write(b"0123456789")
                self.wfile.flush()
                self.close_connection = True
            elif parsed.path.endswith("/ReflectCredentials"):
                text = "|".join(self.headers.get(name) or "-" for name in ("Authorization", "Cookie", "X-Keep"))
                self.reply(200, text.encode())
            elif parsed.path.endswith("/Redirect"):
                self.reply(302, b"", [("Location", parse_qs(parsed.query).get("to", [""])[0])])
            elif parsed.path.endswith("/Error"):
                self.reply(409, b"arbitrary error detail", [("grpc-status", "6"), ("grpc-status-details-bin", status_details(6))])
            elif parsed.path.endswith("/MismatchedDetails"):
                self.reply(409, b"arbitrary error detail", [("grpc-status", "6"), ("grpc-status-details-bin", status_details(9))])
            elif parsed.path.endswith("/MalformedDetails"):
                self.reply(409, b"arbitrary error detail", [("grpc-status", "6"), ("grpc-status-details-bin", "!!!not-base64!!!")])
            elif parsed.path.endswith("/GarbageDetails"):
                self.reply(409, b"arbitrary error detail", [("grpc-status", "6"), ("grpc-status-details-bin", "/////w")])
            else:
                self.reply(200, body, [("X-Colon", "value:with:colons"), ("X-Repeat", "first"), ("X-Repeat", "second"), ("X-Empty", "")])
        except (OSError, BrokenPipeError):
            if parsed.path.endswith("/Hang"):
                with lock: cancelled.add(identifier)
    def frame(self, opcode, payload=b""):
        size = len(payload)
        header = bytes([0x80 | opcode])
        header += bytes([size]) if size < 126 else bytes([126]) + struct.pack("!H", size) if size < 65536 else bytes([127]) + struct.pack("!Q", size)
        self.connection.sendall(header + payload)
    def exact(self, count):
        result = bytearray()
        while len(result) < count:
            data = self.connection.recv(min(count - len(result), 1 << 20))
            if not data: raise EOFError()
            result += data
        return bytes(result)
    def websocket(self):
        parsed = urlsplit(self.path)
        identifier = parse_qs(parsed.query).get("id", [""])[0]
        if parsed.path.endswith("/FailHandshake"):
            with lock: handshake_queries[identifier] = parsed.query
            self.reply(403, b"denied", [("grpc-status", "7"), ("grpc-status-details-bin", status_details(7))]); return
        accept = base64.b64encode(hashlib.sha1((self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        offered = [value.strip() for value in self.headers.get("Sec-WebSocket-Protocol", "").split(",")]
        if PROTOCOL in offered and not parsed.path.endswith("/NoProtocol"): self.send_header("Sec-WebSocket-Protocol", PROTOCOL)
        self.end_headers()
        with lock:
            handshakes[identifier] = self.headers.get("Authorization", "")
            handshake_queries[identifier] = parsed.query
            handshake_paths[identifier] = parsed.path
            started.add(identifier)
        # Only a backstop for abandoned connections. It bounds each recv and each whole sendall, so it must exceed the time
        # the slowest client (the iosX64 simulator on Intel CI runners) takes to write or read a 16 MiB message; at 10 s
        # the peer dropped such a client mid-message and the client saw a broken pipe.
        self.connection.settimeout(60)
        self.close_connection = True
        try:
            if parsed.path.endswith("/Burst"):
                # Default: 32 one-byte frames. With `count` (and optional `size`): `count` frames, each a 4-byte big-endian
                # sequence number padded to `size` bytes, written as fast as the client's TCP window allows.
                query = parse_qs(parsed.query)
                if "count" in query:
                    size = int(query.get("size", ["4"])[0])
                    for number in range(1, int(query["count"][0]) + 1):
                        self.frame(2, struct.pack("!I", number) + bytes(max(0, size - 4)))
                else:
                    for number in range(1, 33): self.frame(2, bytes([number]))
                self.frame(8, struct.pack("!H", 1000))
            elif parsed.path.endswith("/Large"):
                self.frame(2, bytes(int(parse_qs(parsed.query).get("size", ["1"])[0])))
            elif parsed.path.endswith("/Text"):
                self.frame(1, b"not protobuf")
            elif parsed.path.endswith("/Error"):
                if CAPABILITY in offered: self.frame(1, (MARKER + status_details(13)).encode())
                self.frame(8, struct.pack("!H", 4013) + b"arbitrary error detail")
            # A data message may be fragmented (browsers split large messages into ~128 KiB frames): its first frame has the
            # data opcode and FIN clear, then continuation frames (opcode 0) follow, the last with FIN set. Control frames
            # can arrive between fragments. Reassemble before echoing so every client gets back exactly what it sent.
            fragments, fragment_opcode = None, 0
            while True:
                first, second = self.exact(2)
                fin, opcode = first & 128, first & 15
                size = second & 127
                if size == 126: size = struct.unpack("!H", self.exact(2))[0]
                elif size == 127: size = struct.unpack("!Q", self.exact(8))[0]
                if size + (len(fragments) if fragments is not None else 0) > 16777216: raise ValueError("oversized fixture request")
                mask = self.exact(4) if second & 128 else b""
                data = self.exact(size)
                if mask and size: data = (int.from_bytes(data, 'big') ^ int.from_bytes((mask * (size // 4 + 1))[:size], 'big')).to_bytes(size, 'big')
                if opcode in (0, 1, 2) and not (fin and fragments is None):
                    if opcode == 0 and fragments is None: raise ValueError("continuation frame without a message")
                    if opcode != 0 and fragments is not None: raise ValueError("new message before the previous one ended")
                    if opcode != 0: fragments, fragment_opcode = bytearray(), opcode
                    fragments += data
                    if not fin: continue
                    data, opcode, fragments = bytes(fragments), fragment_opcode, None
                if opcode == 8:
                    if not parsed.path.endswith(("/Burst", "/Error")): self.frame(8, struct.pack("!H", 1000))
                    break
                if opcode == 9: self.frame(10, data)
                elif opcode == 2: self.frame(2, data)
                elif opcode == 1 and data.decode() == END:
                    self.frame(8, struct.pack("!H", 1000))
        except (EOFError, OSError): pass
        finally:
            with lock: cancelled.add(identifier)

# socketserver's default listen backlog is 5. Windows resets connections that overflow it (WinHTTP error 12030) where
# Linux drops the SYN and the client retries, so bursts of concurrent calls (the gate test's 50 POSTs) need a deeper queue.
ThreadingHTTPServer.request_queue_size = 128

class TlsServer(ThreadingHTTPServer):
    """Optional TLS (`--tls cert.pem key.pem`): HTTPS and WSS from the same handler. The handshake runs lazily in the
    handler thread so a client that rejects the certificate never blocks the accept loop."""
    context = None
    def get_request(self):
        sock, address = super().get_request()
        return self.context.wrap_socket(sock, server_side=True, do_handshake_on_connect=False), address
    def handle_error(self, request, client_address): pass

if len(sys.argv) == 4 and sys.argv[1] == "--tls":
    server = TlsServer(("127.0.0.1", 0), Peer)
    server.context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server.context.load_cert_chain(sys.argv[2], sys.argv[3])
    scheme = "https"
else:
    server = ThreadingHTTPServer(("127.0.0.1", 0), Peer)
    scheme = "http"
server.daemon_threads = True
print(f"{scheme}://127.0.0.1:{server.server_port}", flush=True)
server.serve_forever()
