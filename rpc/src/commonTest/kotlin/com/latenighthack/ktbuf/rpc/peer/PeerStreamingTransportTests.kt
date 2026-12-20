package com.latenighthack.ktbuf.rpc.peer

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.rpc.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** WebSocket streaming behaviour that must be identical on every platform, against transport_peer.py. */
class PeerStreamingTransportTests {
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

    @Test fun echoesBinaryFramesIncludingEmpty() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Echo", "ds-echo"), {
                for (payload in listOf(byteArrayOf(1, 2, 3), ByteArray(0), ByteArray(70_000) { it.toByte() })) {
                    send(payload)
                    assertSameBytes(payload, receive())
                }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun burstOf32FramesThenEof() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            val frames = drain(client, "ds-burst")
            assertEquals((1..32).toList(), frames.map { it.single().toInt() })
        } finally { client.closeAndJoin() }
    }

    @Test fun eofIsClosedReceiveChannelException() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Burst", "ds-eof"), {
                repeat(32) { receive() }
                assertFailsWith<ClosedReceiveChannelException> { receive() }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun textFrameIsInvalidArgument() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Text", "ds-text"), { receive() }, {}) }
            assertEquals(Codes.INVALID_ARGUMENT, failure.code)
            assertEquals("Expected a binary RPC response", failure.errorMessage)
        } finally { client.closeAndJoin() }
    }

    @Test fun statusMarkerBeforeTheCloseBecomesTheStatus() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Error", "ds-error"), { receive() }, {}) }
            assertEquals(Codes.INTERNAL, failure.code)
            assertEquals("WS", failure.verb)
            assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
            assertEquals("OWNER_MISMATCH", failure.errorInfo?.reason)
        } finally { client.closeAndJoin() }
    }

    @Test fun handshakeRejectionDetailsAreDecoded() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("FailHandshake", "ds-fail"), { receive() }, {}) }
            if (platformReadsRejectedHandshakeStatus) {
                assertEquals(Codes.PERMISSION_DENIED, failure.code)
                assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
            } else {
                // Browsers and Ktor's WinHttp engine expose nothing about a rejected upgrade.
                assertEquals(Codes.UNAVAILABLE, failure.code)
                assertNull(failure.status)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun eachHandshakeAsksForAFreshTicket() = peerTest {
        val provider = Counter()
        val client = HttpRpcClient(peerUrl(), false, provider)
        try {
            // Unary calls never ask for a ticket (the call may be unimplemented while the unary path is not wired).
            runCatching { client.unaryCall(method("Echo", "ds-ticket-unary"), emptyMap(), byteArrayOf(1)) }
            assertEquals(0, provider.calls)
            drain(client, "ds-ticket-1"); drain(client, "ds-ticket-2")
            assertEquals(2, provider.calls)
            assertEquals("id=${uid("ds-ticket-1")}&ktbuf-ticket=t1", peerQuery("handshakequery", "ds-ticket-1"))
            assertEquals("id=${uid("ds-ticket-2")}&ktbuf-ticket=t2", peerQuery("handshakequery", "ds-ticket-2"))
            assertEquals("", peerQuery("handshakequery", "ds-ticket-unary"))
        } finally { client.closeAndJoin() }
    }

    @Test fun nullTicketSendsNothing() = peerTest {
        val client = HttpRpcClient(peerUrl(), false, StreamTicketProvider { null })
        try {
            drain(client, "ds-ticket-null")
            assertEquals("id=${uid("ds-ticket-null")}", peerQuery("handshakequery", "ds-ticket-null"))
        } finally { client.closeAndJoin() }
    }

    @Test fun ticketValueIsPercentEncoded() = peerTest {
        val client = HttpRpcClient(peerUrl(), false, StreamTicketProvider { "x&y" }, "tk")
        try {
            drain(client, "ds-ticket-enc")
            assertEquals("id=${uid("ds-ticket-enc")}&tk=x%26y", peerQuery("handshakequery", "ds-ticket-enc"))
        } finally { client.closeAndJoin() }
    }

    @Test fun customTicketParameterName() = peerTest {
        val client = HttpRpcClient(peerUrl(), false, StreamTicketProvider { "abc" }, "t")
        try {
            drain(client, "ds-ticket-name")
            assertEquals("id=${uid("ds-ticket-name")}&t=abc", peerQuery("handshakequery", "ds-ticket-name"))
        } finally { client.closeAndJoin() }
    }

    @Test fun errorsNeverCarryTheTicket() = peerTest {
        val client = HttpRpcClient(peerUrl(), false, StreamTicketProvider { "secret-ticket" })
        try {
            for (route in listOf("FailHandshake", "Error")) {
                val failure = assertFailsWith<RpcResponseException>(route) { client.serverStreamingCall(method(route, "ds-secret-$route"), { receive() }, {}) }
                assertFalse("secret-ticket" in failure.path, route)
                assertFalse("secret-ticket" in failure.toString(), route)
                assertFalse("secret-ticket" in failure.cause?.toString().orEmpty(), route)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun ticketDoesNotLeakWhenTheConnectionFails() = peerTest {
        // Nothing listens on port 1; the engine's own failure message may embed the ticketed URL.
        val client = HttpRpcClient("127.0.0.1:1", false, StreamTicketProvider { "secret-ticket" })
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Burst"), { receive() }, {}) }
            assertFalse("secret-ticket" in failure.toString())
            assertFalse("secret-ticket" in failure.path)
            assertFalse("secret-ticket" in failure.cause?.toString().orEmpty())
        } finally { client.closeAndJoin() }
    }

    @Test fun providerFailurePropagatesAndNothingOpens() = peerTest {
        val boom = IllegalStateException("provider failed")
        val client = HttpRpcClient(peerUrl(), false, StreamTicketProvider { throw boom })
        var ready = false
        try {
            val failure = assertFailsWith<IllegalStateException> { client.serverStreamingCall(method("Burst", "ds-provider"), { receive() }, { ready = true }) }
            assertEquals("provider failed", failure.message) // coroutines may rethrow a stack-trace-recovered copy
            assertFalse(ready)
        } finally { client.closeAndJoin() }
    }

    @Test fun reservedTicketParameterIsInvalidArgument() = peerTest {
        val provider = Counter()
        val client = HttpRpcClient(peerUrl(), false, provider)
        try {
            val failure = assertFailsWith<RpcResponseException> {
                client.serverStreamingCall(method("Burst", extra = mapOf("ktbuf-ticket" to "mine")), { receive() }, {})
            }
            assertEquals(Codes.INVALID_ARGUMENT, failure.code)
            assertEquals(0, provider.calls)
        } finally { client.closeAndJoin() }
    }

    @Test fun protocolHeaderIsReserved() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            for (name in listOf("Sec-WebSocket-Protocol", "sec-websocket-protocol")) {
                val failure = assertFailsWith<IllegalArgumentException> {
                    client.serverStreamingCall(method("Echo", "ds-reserved"), mapOf(name to "x"), { receive() }, {})
                }
                assertEquals("RPC protocol header is reserved", failure.message)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun halfCloseSendsTheEndMarkerAndTheStreamEnds() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Echo", "ds-half"), {
                send(byteArrayOf(9)); assertContentEquals(byteArrayOf(9), receive())
                closeOutbound()
                closeOutbound() // idempotent
                if (platformEndsHalfClosedStreamCleanly) assertFailsWith<ClosedReceiveChannelException> { receive() } else assertFails { receive() }
                assertFails { send(byteArrayOf(1)) } // IllegalStateException on native/JVM, an RpcResponseException on JS
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun halfCloseWithoutTheSelectedProtocolIsUnimplemented() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            if (platformConnectsWithoutSelectedStreamProtocol) {
                client.serverStreamingCall(method("NoProtocol", "ds-noproto"), {
                    send(byteArrayOf(1)); assertContentEquals(byteArrayOf(1), receive())
                    val failure = assertFailsWith<RpcResponseException> { closeOutbound() }
                    assertEquals(Codes.UNIMPLEMENTED, failure.code)
                    assertEquals("Peer does not support request half-close", failure.errorMessage)
                }, {})
            } else {
                // Node ws and browsers refuse a server that does not select the offered subprotocol.
                val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("NoProtocol", "ds-noproto"), { receive() }, {}) }
                assertEquals(Codes.UNAVAILABLE, failure.code)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun readyCallbackFiresBeforeTheBlock() = peerTest {
        val client = HttpRpcClient(peerUrl())
        val order = mutableListOf<String>()
        try {
            client.serverStreamingCall(method("Echo", "ds-ready"), { order += "block" }, { order += "ready" })
            assertEquals(listOf("ready", "block"), order)
        } finally { client.closeAndJoin() }
    }

    @Test fun callerHeadersReachTheHandshakeOrAreRejectedWhereTheBrowserCannotSendThem() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            if (platformCanSendHandshakeHeaders) {
                client.serverStreamingCall(method("Echo", "ds-auth"), mapOf("Authorization" to "Bearer common"), { send(byteArrayOf(1)); receive() }, {})
                assertEquals("Bearer common", peerQuery("handshake", "ds-auth"))
            } else {
                val failure = assertFailsWith<RpcResponseException> {
                    client.serverStreamingCall(method("Echo", "ds-auth"), mapOf("Authorization" to "unsupported"), { error("unexpected") }, {})
                }
                assertEquals(Codes.UNIMPLEMENTED, failure.code)
            }
        } finally { client.closeAndJoin() }
    }

    @Test fun apiGatewayAndDirectPathsReachThePeer() = peerTest {
        for ((gateway, expected) in listOf(false to "/api/peer.Transport/Echo", true to "/ws_peer_Transport_Echo")) {
            val client = HttpRpcClient(peerUrl(), gateway)
            try {
                val id = "ds-path-$gateway"
                client.serverStreamingCall(method("Echo", id), { send(byteArrayOf(1)); receive() }, {})
                assertEquals(expected, peerQuery("handshakepath", id))
            } finally { client.closeAndJoin() }
        }
    }

    private suspend fun cancelled(id: String): Boolean {
        repeat(40) {
            if (peerQuery("cancelled", id) == "true") return true
            delay(50)
        }
        return false
    }

    @Test fun closeInboundStopsDeliveryAndClosesTheSocket() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Echo", "ds-closein"), {
                send(byteArrayOf(1)); receive()
                closeInbound()
                assertFails { receive() } // ClosedReceiveChannelException, or a CancellationException on JS
            }, {})
            assertTrue(cancelled("ds-closein"), "peer did not observe the close")
        } finally { client.closeAndJoin() }
    }

    @Test fun cancellationClosesTheSocket() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            val opened = CompletableDeferred<Unit>()
            val job = launch { client.serverStreamingCall(method("Echo", "ds-cancel"), { receive() }, { opened.complete(Unit) }) }
            opened.await()
            assertEquals("false", peerQuery("cancelled", "ds-cancel"))
            job.cancelAndJoin()
            assertTrue(cancelled("ds-cancel"), "peer did not observe the close")
        } finally { client.closeAndJoin() }
    }

    @Test fun closingTheClientCancelsOpenStreams() = peerTest {
        val client = HttpRpcClient(peerUrl())
        try {
            val opened = CompletableDeferred<Unit>()
            val job = launch { client.serverStreamingCall(method("Echo", "ds-dispose"), { receive() }, { opened.complete(Unit) }) }
            opened.await()
            client.closeAndJoin()
            withTimeout(5_000) { job.join() } // Apple ends the call shortly after closeAndJoin returns; others have already cancelled it
            assertTrue(cancelled("ds-dispose"))
        } finally { client.closeAndJoin() }
    }

    @Test fun largeMessagesRoundTrip() = peerTest(60.seconds) {
        val client = HttpRpcClient(peerUrl())
        try {
            // Per-step timings go into any failure, so a slow platform (e.g. the iosX64 simulator) shows where time went.
            val steps = mutableListOf<String>()
            client.serverStreamingCall(method("Echo", "ds-large"), {
                for (size in listOf(1_142_787, 2 * 1024 * 1024, 5_000_000, 8 * 1024 * 1024, 16 * 1024 * 1024).filter { it <= platformMaxOutboundMessageBytes }) {
                    var mark = TimeSource.Monotonic.markNow()
                    fun step(name: String) { steps += "$size $name ${mark.elapsedNow().inWholeMilliseconds}ms"; mark = TimeSource.Monotonic.markNow() }
                    try {
                        val payload = ByteArray(size) { (it % 251).toByte() }
                        step("built")
                        send(payload)
                        step("sent")
                        val echoed = receive()
                        step("received")
                        assertSameBytes(payload, echoed, "echo of $size bytes")
                        step("compared")
                    } catch (failure: Throwable) {
                        if (failure is CancellationException) throw failure
                        throw AssertionError("$size-byte echo failed after [${steps.joinToString()}] (${mark.elapsedNow().inWholeMilliseconds}ms into the step): $failure", failure)
                    }
                }
            }, {})
            println("largeMessagesRoundTrip timings: ${steps.joinToString()}")
        } finally { client.closeAndJoin() }
    }

    @Test fun largeInboundMessageWithinTheLimitIsDelivered() = peerTest(60.seconds) {
        val client = HttpRpcClient(peerUrl())
        try {
            val size = 12_000_000
            client.serverStreamingCall(method("Large", "ds-largein", mapOf("size" to "$size")), { assertEquals(size, receive().size) }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun inboundMessageOverTheLimitIsResourceExhausted() = peerTest(60.seconds) {
        val client = HttpRpcClient(peerUrl())
        try {
            val size = com.latenighthack.ktbuf.ProtobufLimits().maxMessageBytes + 1
            val failure = assertFailsWith<RpcResponseException> {
                client.serverStreamingCall(method("Large", "ds-toolargein", mapOf("size" to "$size")), { receive() }, {})
            }
            if (platformReportsOversizedInboundAsResourceExhausted) assertEquals(Codes.RESOURCE_EXHAUSTED, failure.code)
            else assertNotEquals(Codes.OK, failure.code) // Foundation surfaces it as UNKNOWN
        } finally { client.closeAndJoin() }
    }

    @Test fun outboundFrameOverTheLimitIsResourceExhausted() = peerTest(60.seconds) {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Echo", "ds-toolarge"), {
                val failure = assertFailsWith<RpcResponseException> { send(ByteArray(com.latenighthack.ktbuf.ProtobufLimits().maxMessageBytes + 1)) }
                assertEquals(Codes.RESOURCE_EXHAUSTED, failure.code)
                assertTrue(failure.errorMessage.contains("byte limit"), failure.errorMessage)
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun framesQueueWhileTheConsumerIsSlow() = peerTest {
        // The Burst peer sends 32 frames before the consumer reads; they fit in the 64-message queue and none are lost.
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Burst", "ds-slow"), {
                delay(300)
                val got = mutableListOf<Int>()
                try { while (true) got += receive().single().toInt() } catch (_: ClosedReceiveChannelException) {}
                assertEquals((1..32).toList(), got)
            }, {})
        } finally { client.closeAndJoin() }
    }

    private suspend fun slowlyDrainCountedBurst(id: String, count: Int, size: Int) {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Burst", id, mapOf("count" to "$count", "size" to "$size")), {
                delay(300) // Let the burst back up behind the client's flow control before reading anything.
                var expected = 1
                try {
                    while (true) {
                        val frame = receive()
                        assertEquals(size, frame.size)
                        val number = frame.take(4).fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xff) }
                        assertEquals(expected++, number)
                        if (number % 64 == 0) delay(2)
                    }
                } catch (_: ClosedReceiveChannelException) {}
                assertEquals(count + 1, expected)
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun burstFarBeyondTheFrameQueueIsFlowControlled() = peerTest(60.seconds) {
        // 2000 frames against a 64-frame inbound queue: the transport stops reading instead of failing the call.
        slowlyDrainCountedBurst("ds-flood", 2000, 64)
    }

    @Test fun burstBeyondTheByteBudgetIsFlowControlled() = peerTest(60.seconds) {
        // 24 MiB against the 16 MiB inbound byte budget (and within the 32 MiB browser buffer).
        slowlyDrainCountedBurst("ds-floodbytes", 24, 1024 * 1024)
    }
}
