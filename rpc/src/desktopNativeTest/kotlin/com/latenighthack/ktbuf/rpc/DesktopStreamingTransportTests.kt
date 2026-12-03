@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import platform.posix.getenv
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlin.test.*

/** Streaming transport against the loopback peer (transport_peer.py), ported from the macOS and JVM suites. */
class DesktopStreamingTransportTests {
    private fun peer(): String = checkNotNull(getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }.toKString()
    private fun method(name: String, id: String? = null, extra: Map<String, String> = emptyMap()) =
        RpcMethodSpecifier("peer", "Transport", name, (if (id == null) emptyMap() else mapOf("id" to id)) + extra)
    private fun test(timeout: Long = 30_000, body: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(timeout) { coroutineScope { body() } } }

    /** Peer query endpoints (/handshake, /handshakequery, /cancelled) over a plain Ktor client, independent of the unary path. */
    private suspend fun query(path: String, id: String): String {
        val http = io.ktor.client.HttpClient(desktopEngine())
        try { return http.get("${peer()}/peer.Transport/$path?id=$id").bodyAsText() } finally { http.close() }
    }

    private class Counter : StreamTicketProvider {
        var calls = 0
        override suspend fun ticket(method: RpcMethodSpecifier): String? = "t${++calls}"
    }

    private suspend fun drain(client: HttpRpcClient, id: String): List<ByteArray> {
        val received = mutableListOf<ByteArray>()
        client.serverStreamingCall(method("Burst", id), {
            try { while (true) received += receive() } catch (_: ClosedReceiveChannelException) {}
        }, {})
        return received
    }

    @Test fun echoesBinaryFramesIncludingEmpty() = test {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Echo", "ds-echo"), {
                for (payload in listOf(byteArrayOf(1, 2, 3), ByteArray(0), ByteArray(70_000) { it.toByte() })) {
                    send(payload)
                    assertContentEquals(payload, receive())
                }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun burstOf32FramesThenEof() = test {
        val client = HttpRpcClient(peer())
        try {
            val frames = drain(client, "ds-burst")
            assertEquals((1..32).toList(), frames.map { it.single().toInt() })
        } finally { client.closeAndJoin() }
    }

    @Test fun eofIsClosedReceiveChannelException() = test {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Burst", "ds-eof"), {
                repeat(32) { receive() }
                assertFailsWith<ClosedReceiveChannelException> { receive() }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun textFrameIsInvalidArgument() = test {
        val client = HttpRpcClient(peer())
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Text", "ds-text"), { receive() }, {}) }
            assertEquals(Codes.INVALID_ARGUMENT, failure.code)
            assertEquals("Expected a binary RPC response", failure.errorMessage)
        } finally { client.closeAndJoin() }
    }

    @Test fun statusMarkerBeforeTheCloseBecomesTheStatus() = test {
        val client = HttpRpcClient(peer())
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Error", "ds-error"), { receive() }, {}) }
            assertEquals(Codes.INTERNAL, failure.code)
            assertEquals("WS", failure.verb)
            assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
            assertEquals("OWNER_MISMATCH", failure.errorInfo?.reason)
        } finally { client.closeAndJoin() }
    }

    @Test fun handshakeRejectionDetailsAreDecoded() = test {
        val client = HttpRpcClient(peer())
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("FailHandshake", "ds-fail"), { receive() }, {}) }
            assertEquals(Codes.PERMISSION_DENIED, failure.code)
            assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
        } finally { client.closeAndJoin() }
    }

    @Test fun eachHandshakeAsksForAFreshTicket() = test {
        val provider = Counter()
        val client = HttpRpcClient(peer(), false, provider)
        try {
            // Unary calls never ask for a ticket (the call may be unimplemented while the unary path is not wired).
            runCatching { client.unaryCall(method("Echo", "ds-ticket-unary"), emptyMap(), byteArrayOf(1)) }
            assertEquals(0, provider.calls)
            drain(client, "ds-ticket-1"); drain(client, "ds-ticket-2")
            assertEquals(2, provider.calls)
            assertEquals("id=ds-ticket-1&ktbuf-ticket=t1", query("handshakequery", "ds-ticket-1"))
            assertEquals("id=ds-ticket-2&ktbuf-ticket=t2", query("handshakequery", "ds-ticket-2"))
            assertEquals("", query("handshakequery", "ds-ticket-unary"))
        } finally { client.closeAndJoin() }
    }

    @Test fun customTicketParameterName() = test {
        val client = HttpRpcClient(peer(), false, StreamTicketProvider { "abc" }, "t")
        try {
            drain(client, "ds-ticket-name")
            assertEquals("id=ds-ticket-name&t=abc", query("handshakequery", "ds-ticket-name"))
        } finally { client.closeAndJoin() }
    }

    @Test fun errorsNeverCarryTheTicket() = test {
        val client = HttpRpcClient(peer(), false, StreamTicketProvider { "secret-ticket" })
        try {
            for (route in listOf("FailHandshake", "Error")) {
                val failure = assertFailsWith<RpcResponseException>(route) { client.serverStreamingCall(method(route, "ds-secret-$route"), { receive() }, {}) }
                assertFalse("secret-ticket" in failure.path, route)
                assertFalse("secret-ticket" in failure.toString(), route)
                assertFalse("secret-ticket" in failure.cause?.toString().orEmpty(), route)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun ticketDoesNotLeakWhenTheConnectionFails() = test {
        // Nothing listens on port 1; the engine's own failure message may embed the ticketed URL.
        val client = HttpRpcClient("127.0.0.1:1", false, StreamTicketProvider { "secret-ticket" })
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Burst"), { receive() }, {}) }
            assertFalse("secret-ticket" in failure.toString())
            assertFalse("secret-ticket" in failure.path)
            assertFalse("secret-ticket" in failure.cause?.toString().orEmpty())
        } finally { client.closeAndJoin() }
    }

    @Test fun sanitizedMessagesDropTheTicketInEveryForm() {
        val target = StreamTarget("ws://h/p?id=1&ktbuf-ticket=a%2Fb%20c%2Bd", "ws://h/p?id=1")
        val messages = listOf(
            "failed ws://h/p?id=1&ktbuf-ticket=a%2Fb%20c%2Bd",
            "bad query value a%2Fb%20c%2Bd",
            "decoded a/b c+d",
            "reencoded a%2Fb+c%2Bd and a/b%20c+d",
        )
        for (message in messages) {
            val cleaned = sanitized(RuntimeException(message), target).message.orEmpty()
            for (leak in listOf("a%2Fb", "a/b", "ktbuf-ticket")) assertFalse(leak in cleaned, "$leak in '$cleaned'")
        }
        assertTrue("ws://h/p?id=1" in sanitized(RuntimeException("failed ws://h/p?id=1&ktbuf-ticket=a%2Fb%20c%2Bd"), target).message.orEmpty())
    }

    @Test fun providerFailurePropagatesAndNothingOpens() = test {
        val boom = IllegalStateException("provider failed")
        val client = HttpRpcClient(peer(), false, StreamTicketProvider { throw boom })
        var ready = false
        try {
            val failure = assertFailsWith<IllegalStateException> { client.serverStreamingCall(method("Burst", "ds-provider"), { receive() }, { ready = true }) }
            assertSame(boom, failure)
            assertFalse(ready)
        } finally { client.closeAndJoin() }
    }

    @Test fun reservedTicketParameterIsInvalidArgument() = test {
        val provider = Counter()
        val client = HttpRpcClient(peer(), false, provider)
        try {
            val failure = assertFailsWith<RpcResponseException> {
                client.serverStreamingCall(method("Burst", extra = mapOf("ktbuf-ticket" to "mine")), { receive() }, {})
            }
            assertEquals(Codes.INVALID_ARGUMENT, failure.code)
            assertEquals(0, provider.calls)
        } finally { client.closeAndJoin() }
    }

    @Test fun protocolHeaderIsReserved() = test {
        val client = HttpRpcClient(peer())
        try {
            for (name in listOf("Sec-WebSocket-Protocol", "sec-websocket-protocol")) {
                val failure = assertFailsWith<IllegalArgumentException> {
                    client.serverStreamingCall(method("Echo", "ds-reserved"), mapOf(name to "x"), { receive() }, {})
                }
                assertEquals("RPC protocol header is reserved", failure.message)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun halfCloseSendsTheEndMarkerAndTheStreamEnds() = test {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Echo", "ds-half"), {
                send(byteArrayOf(9)); assertContentEquals(byteArrayOf(9), receive())
                closeOutbound()
                closeOutbound() // idempotent
                assertFailsWith<ClosedReceiveChannelException> { receive() }
                val failure = assertFailsWith<IllegalStateException> { send(byteArrayOf(1)) }
                assertEquals("Request stream is closed", failure.message)
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun halfCloseWithoutTheSelectedProtocolIsUnimplemented() = test {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("NoProtocol", "ds-noproto"), {
                send(byteArrayOf(1)); assertContentEquals(byteArrayOf(1), receive())
                val failure = assertFailsWith<RpcResponseException> { closeOutbound() }
                assertEquals(Codes.UNIMPLEMENTED, failure.code)
                assertEquals("Peer does not support request half-close", failure.errorMessage)
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun readyCallbackFiresBeforeTheBlock() = test {
        val client = HttpRpcClient(peer())
        val order = mutableListOf<String>()
        try {
            client.serverStreamingCall(method("Echo", "ds-ready"), { order += "block" }, { order += "ready" })
            assertEquals(listOf("ready", "block"), order)
        } finally { client.closeAndJoin() }
    }

    @Test fun callerHeadersReachTheHandshake() = test {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Echo", "ds-auth"), mapOf("Authorization" to "Bearer desktop"), { send(byteArrayOf(1)); receive() }, {})
            assertEquals("Bearer desktop", query("handshake", "ds-auth"))
        } finally { client.closeAndJoin() }
    }

    @Test fun apiGatewayAndDirectPathsReachThePeer() = test {
        for ((gateway, expected) in listOf(false to "/api/peer.Transport/Echo", true to "/ws_peer_Transport_Echo")) {
            val client = HttpRpcClient(peer(), gateway)
            try {
                val id = "ds-path-$gateway"
                client.serverStreamingCall(method("Echo", id), { send(byteArrayOf(1)); receive() }, {})
                assertEquals(expected, query("handshakepath", id))
            } finally { client.closeAndJoin() }
        }
    }

    private suspend fun cancelled(id: String): Boolean {
        repeat(40) {
            if (query("cancelled", id) == "true") return true
            delay(50)
        }
        return false
    }

    @Test fun closeInboundStopsDeliveryAndClosesTheSocket() = test {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Echo", "ds-closein"), {
                send(byteArrayOf(1)); receive()
                closeInbound()
                assertFailsWith<ClosedReceiveChannelException> { receive() }
            }, {})
            assertTrue(cancelled("ds-closein"), "peer did not observe the close")
        } finally { client.closeAndJoin() }
    }

    @Test fun cancellationClosesTheSocket() = test {
        val client = HttpRpcClient(peer())
        try {
            val opened = CompletableDeferred<Unit>()
            val job = launch { client.serverStreamingCall(method("Echo", "ds-cancel"), { receive() }, { opened.complete(Unit) }) }
            opened.await()
            assertEquals("false", query("cancelled", "ds-cancel"))
            job.cancelAndJoin()
            assertTrue(cancelled("ds-cancel"), "peer did not observe the close")
        } finally { client.closeAndJoin() }
    }

    @Test fun closingTheClientCancelsOpenStreams() = test {
        val client = HttpRpcClient(peer())
        try {
            val opened = CompletableDeferred<Unit>()
            val job = launch { client.serverStreamingCall(method("Echo", "ds-dispose"), { receive() }, { opened.complete(Unit) }) }
            opened.await()
            client.closeAndJoin()
            assertTrue(job.isCancelled)
            assertTrue(cancelled("ds-dispose"))
        } finally { client.closeAndJoin() }
    }

    @Test fun largeMessagesRoundTrip() = test(60_000) {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Echo", "ds-large"), {
                for (size in listOf(1_142_787, 5_000_000, 8 * 1024 * 1024, 16 * 1024 * 1024)) {
                    val payload = ByteArray(size) { (it % 251).toByte() }
                    send(payload)
                    assertContentEquals(payload, receive())
                }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun largeInboundMessageWithinTheLimitIsDelivered() = test(60_000) {
        val client = HttpRpcClient(peer())
        try {
            val size = 12_000_000
            client.serverStreamingCall(method("Large", "ds-largein", mapOf("size" to "$size")), { assertEquals(size, receive().size) }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun inboundMessageOverTheLimitIsResourceExhausted() = test(60_000) {
        val client = HttpRpcClient(peer())
        try {
            val size = com.latenighthack.ktbuf.ProtobufLimits().maxMessageBytes + 1
            val failure = assertFailsWith<RpcResponseException> {
                client.serverStreamingCall(method("Large", "ds-toolargein", mapOf("size" to "$size")), { receive() }, {})
            }
            assertEquals(Codes.RESOURCE_EXHAUSTED, failure.code)
        } finally { client.closeAndJoin() }
    }

    @Test fun outboundFrameOverTheLimitIsResourceExhausted() = test(60_000) {
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Echo", "ds-toolarge"), {
                val failure = assertFailsWith<RpcResponseException> { send(ByteArray(com.latenighthack.ktbuf.ProtobufLimits().maxMessageBytes + 1)) }
                assertEquals(Codes.RESOURCE_EXHAUSTED, failure.code)
                assertEquals("RPC frame exceeds byte limit", failure.errorMessage)
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun framesQueueWhileTheConsumerIsSlow() = test {
        // The Burst peer sends 32 frames before the consumer reads; they fit in the 64-message queue and none are lost.
        val client = HttpRpcClient(peer())
        try {
            client.serverStreamingCall(method("Burst", "ds-slow"), {
                delay(300)
                val got = mutableListOf<Int>()
                try { while (true) got += receive().single().toInt() } catch (_: ClosedReceiveChannelException) {}
                assertEquals((1..32).toList(), got)
            }, {})
        } finally { client.closeAndJoin() }
    }
}
