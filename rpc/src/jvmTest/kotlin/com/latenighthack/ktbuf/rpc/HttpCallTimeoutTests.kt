package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.RpcMethodSpecifier
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** A configured call timeout replaces OkHttp's 10 s read timeout for unary calls. */
class HttpCallTimeoutTests {
    private val method = RpcMethodSpecifier("p", "S", "M")

    /** Answers one request with [body] after [delayMillis]. */
    private fun slowServer(delayMillis: Long, body: ByteArray): Pair<ServerSocket, Thread> {
        val listener = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            runCatching {
                listener.accept().use { socket ->
                    val input = socket.getInputStream()
                    var headers = ""
                    while (!headers.endsWith("\r\n\r\n")) {
                        val byte = input.read(); if (byte < 0) return@use
                        headers += byte.toChar()
                    }
                    val length = Regex("(?i)content-length: *(\\d+)").find(headers)?.groupValues?.get(1)?.toInt() ?: 0
                    repeat(length) { input.read() }
                    Thread.sleep(delayMillis)
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: application/proto\r\nContent-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    socket.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
                }
            }
        }
        return listener to worker
    }

    @Test fun `a response slower than the configured timeout fails the call`() = runBlocking {
        val (listener, worker) = slowServer(1_500, byteArrayOf(1))
        try {
            val client = HttpRpcClient("127.0.0.1:${listener.localPort}", false, 300)
            val started = System.nanoTime()
            val error = runCatching { withTimeout(5_000) { client.unaryCall(method, emptyMap(), byteArrayOf()) } }.exceptionOrNull()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(error is IOException, "expected a transport timeout, got $error")
            assertTrue(elapsedMs < 1_400, "timed out after $elapsedMs ms")
        } finally { listener.close(); worker.join(3_000) }
    }

    @Test fun `a longer configured timeout outlasts the default ten second read timeout`() = runBlocking {
        val (listener, worker) = slowServer(11_000, byteArrayOf(4, 2))
        try {
            val client = HttpRpcClient("127.0.0.1:${listener.localPort}", false, 15_000)
            val response = withTimeout(20_000) { client.unaryCall(method, emptyMap(), byteArrayOf()) }
            assertContentEquals(byteArrayOf(4, 2), response.data)
        } finally { listener.close(); worker.join(3_000) }
    }
}
