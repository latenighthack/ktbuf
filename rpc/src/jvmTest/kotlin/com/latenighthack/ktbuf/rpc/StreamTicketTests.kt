package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.*
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.*

/** Request-line shape against a raw socket recorder; the behavioural ticket cases live in the shared peer suite. */
class StreamTicketTests {
    /** Records each request line; rejects WebSocket upgrades with 403 and answers other requests with an empty 200. */
    private class Recorder : AutoCloseable {
        val listener = ServerSocket(0)
        val requestLines = CopyOnWriteArrayList<String>()
        val worker = thread(isDaemon = true) {
            try {
                while (true) {
                    val socket = listener.accept()
                    thread(isDaemon = true) {
                        socket.use {
                            val input = it.getInputStream()
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) return@use; head.append(b.toChar()) }
                            requestLines.add(head.lineSequence().first())
                            val upgrade = head.contains("Upgrade: websocket", ignoreCase = true)
                            val status = if (upgrade) "403 Forbidden" else "200 OK"
                            it.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        }
                    }
                }
            } catch (_: java.io.IOException) {}
        }
        val host get() = "127.0.0.1:${listener.localPort}"
        override fun close() { listener.close() }
    }

    private suspend fun stream(client: HttpRpcClient, method: RpcMethodSpecifier) =
        assertFailsWith<RpcResponseException> { withTimeout(5000) { client.serverStreamingCall(method, { receive() }, {}) } }

    @Test fun ticketUsesQuestionMarkWithoutQueryAndCustomParameter() = runBlocking<Unit> {
        Recorder().use { peer ->
            val client = HttpRpcClient(peer.host, false, StreamTicketProvider { "x&y" }, "tk")
            stream(client, RpcMethodSpecifier("p", "S", "M"))
            assertEquals("/api/p.S/M?tk=x%26y", peer.requestLines.single().split(' ')[1])
        }
    }

    @Test fun nullTicketSendsNothing() = runBlocking<Unit> {
        Recorder().use { peer ->
            stream(HttpRpcClient(peer.host, false, StreamTicketProvider { null }), RpcMethodSpecifier("p", "S", "M"))
            assertEquals("/api/p.S/M", peer.requestLines.single().split(' ')[1])
        }
    }
}
