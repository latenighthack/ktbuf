package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.*
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.*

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

    private class Counter : StreamTicketProvider {
        var calls = 0
        override suspend fun ticket(method: RpcMethodSpecifier): String? = "t${++calls}"
    }

    private suspend fun stream(client: HttpRpcClient, method: RpcMethodSpecifier) =
        assertFailsWith<RpcResponseException> { withTimeout(5000) { client.serverStreamingCall(method, { receive() }, {}) } }

    @Test fun everyHandshakeGetsAFreshTicketAndUnaryCallsGetNone() = runBlocking<Unit> {
        Recorder().use { peer ->
            val provider = Counter()
            val client = HttpRpcClient(peer.host, false, provider)
            val method = RpcMethodSpecifier("p", "S", "M", mapOf("id" to "a b"))
            client.unaryCall(method, emptyMap(), byteArrayOf())
            assertEquals(0, provider.calls)
            val first = stream(client, method)
            val second = stream(client, method)
            assertEquals(2, provider.calls)
            val streamLines = peer.requestLines.filter { it.startsWith("GET") }
            assertEquals(listOf("/api/p.S/M?id=a%20b&ktbuf-ticket=t1", "/api/p.S/M?id=a%20b&ktbuf-ticket=t2"), streamLines.map { it.split(' ')[1] })
            assertTrue(peer.requestLines.single { it.startsWith("POST") }.let { "ktbuf-ticket" !in it })
            for (failure in listOf(first, second)) {
                assertFalse("ktbuf-ticket" in failure.path, failure.path)
                assertFalse("t1" in failure.message.orEmpty() || "t2" in failure.message.orEmpty() || "ktbuf-ticket" in failure.toString(), failure.toString())
            }
        }
    }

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

    @Test fun conflictingAdditionalParameterIsInvalidArgumentAndConsumesNoTicket() = runBlocking<Unit> {
        val provider = Counter()
        val client = HttpRpcClient("127.0.0.1:1", false, provider)
        val failure = assertFailsWith<RpcResponseException> {
            client.serverStreamingCall(RpcMethodSpecifier("p", "S", "M", mapOf("ktbuf-ticket" to "mine")), { receive() }, {})
        }
        assertEquals(Codes.INVALID_ARGUMENT, failure.code)
        assertEquals(0, provider.calls)
    }

    @Test fun providerFailureFailsTheCallWithThatException() = runBlocking<Unit> {
        val client = HttpRpcClient("127.0.0.1:1", false, StreamTicketProvider { throw IllegalStateException("no ticket") })
        val failure = assertFailsWith<IllegalStateException> { client.serverStreamingCall(RpcMethodSpecifier("p", "S", "M"), { receive() }, {}) }
        assertEquals("no ticket", failure.message)
    }
}
