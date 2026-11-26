package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.*
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.*

class StatusDetailsHttpTests {
    // google.rpc.Status(code = 6, "x", [Any(ErrorInfo(reason = "R", domain = "d"))]).
    private val details: String = run {
        val url = "type.googleapis.com/google.rpc.ErrorInfo".toByteArray()
        val info = byteArrayOf(10, 1, 'R'.code.toByte(), 18, 1, 'd'.code.toByte())
        val any = byteArrayOf(10, url.size.toByte()) + url + byteArrayOf(18, info.size.toByte()) + info
        val status = byteArrayOf(8, 6, 18, 1, 'x'.code.toByte(), 26, any.size.toByte()) + any
        java.util.Base64.getEncoder().withoutPadding().encodeToString(status)
    }

    private suspend fun respondOnce(raw: String, call: suspend (String) -> Unit) {
        val listener = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            listener.accept().use { socket ->
                val input = socket.getInputStream()
                var suffix = ""
                while (!suffix.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) return@use; suffix = (suffix + b.toChar()).takeLast(4) }
                socket.getOutputStream().write(raw.toByteArray())
            }
        }
        try { call("127.0.0.1:${listener.localPort}") } finally { listener.close(); worker.join(2000) }
    }

    @Test fun contradictory200WithGrpcStatusIsDataLossWithoutDetails() = runBlocking<Unit> {
        respondOnce("HTTP/1.1 200 OK\r\ngrpc-status: 6\r\ngrpc-status-details-bin: $details\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") { host ->
            // 200 with grpc-status 6 is contradictory (409 expected), so the client reports DATA_LOSS and drops the mismatched details.
            val failure = assertFailsWith<RpcResponseException> { HttpRpcClient(host).unaryCall(RpcMethodSpecifier("p", "S", "M"), emptyMap(), byteArrayOf()) }
            assertEquals(Codes.DATA_LOSS, failure.code)
            assertNull(failure.status)
        }
    }

    @Test fun matchingStatusAndDetailsAreAttached() = runBlocking<Unit> {
        respondOnce("HTTP/1.1 409 Conflict\r\ngrpc-status: 6\r\ngrpc-status-details-bin: $details\r\nContent-Length: 1\r\nConnection: close\r\n\r\nx") { host ->
            val failure = assertFailsWith<RpcResponseException> { HttpRpcClient(host).unaryCall(RpcMethodSpecifier("p", "S", "M"), emptyMap(), byteArrayOf()) }
            assertEquals(Codes.ALREADY_EXISTS, failure.code)
            assertEquals("R", failure.errorInfo?.reason)
            assertEquals("d", failure.errorInfo?.domain)
        }
    }

    @Test fun handshakeRejectionDetailsAreAttached() = runBlocking<Unit> {
        respondOnce("HTTP/1.1 409 Conflict\r\ngrpc-status: 6\r\ngrpc-status-details-bin: $details\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") { host ->
            val failure = assertFailsWith<RpcResponseException> { HttpRpcClient(host).serverStreamingCall(RpcMethodSpecifier("p", "S", "M"), { receive() }, {}) }
            assertEquals(Codes.ALREADY_EXISTS, failure.code)
            assertEquals("R", failure.errorInfo?.reason)
        }
    }
}
