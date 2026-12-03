package com.latenighthack.ktbuf.rpc.peer

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.rpc.*
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.proto.rpcHeader
import kotlinx.coroutines.*
import kotlin.test.*

/** Unary and plain-HTTP behaviour that must be identical on every platform, against transport_peer.py. */
class PeerUnaryTransportTests {
    private val plain = PlatformHttpClient()
    private suspend fun flag(kind: String, id: String) = peerQuery(kind, id) == "true"
    private suspend fun awaitFlag(kind: String, id: String) = withTimeout(5_000) { while (!flag(kind, id)) delay(20) }

    @Test fun echoRoundTripSendsCallerHeaders() = peerTest {
        val response = HttpRpcClient(peerUrl()).unaryCall(method("Echo"), mapOf("X-Caller" to "me"), byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), response.data)
        assertContentEquals(byteArrayOf(), HttpRpcClient(peerUrl()).unaryCall(method("Echo"), emptyMap(), byteArrayOf()).data)
    }

    @Test fun apiGatewayPathIsUsed() = peerTest {
        val response = HttpRpcClient(peerUrl(), true).unaryCall(method("Echo"), emptyMap(), byteArrayOf(9))
        assertContentEquals(byteArrayOf(9), response.data)
    }

    @Test fun responseHeadersKeepColonsRepeatsAndEmptyValues() = peerTest {
        val response = HttpRpcClient(peerUrl()).unaryCall(method("Headers"), emptyMap(), byteArrayOf(1))
        assertContentEquals(byteArrayOf(1), response.data)
        assertEquals("value:with:colons", response.headers.rpcHeader("X-COLON"))
        if (platformJoinsRepeatedResponseHeaders) assertEquals("first, second", response.headers.rpcHeader("x-repeat"))
        else assertEquals("second", response.headers.rpcHeader("x-repeat"))
        assertEquals("", response.headers.rpcHeader("x-empty"))
        assertFalse(response.headers.containsKey(""))
        if (platformLowercasesResponseHeaderKeys) assertTrue(response.headers.keys.all { it == it.lowercase() })
    }

    @Test fun httpErrorCarriesStatusMessageAndDetails() = peerTest {
        val failure = assertFailsWith<RpcResponseException> { HttpRpcClient(peerUrl()).unaryCall(method("Error"), emptyMap(), byteArrayOf()) }
        assertEquals(Codes.ALREADY_EXISTS, failure.code)
        assertTrue(failure.errorMessage.contains("arbitrary error detail"))
        assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
        assertEquals("basket.example", failure.errorInfo?.domain)
    }

    @Test fun mismatchedMalformedAndGarbageDetailsAreDropped() = peerTest {
        for (name in listOf("MismatchedDetails", "MalformedDetails", "GarbageDetails")) {
            val failure = assertFailsWith<RpcResponseException>(name) { HttpRpcClient(peerUrl()).unaryCall(method(name), emptyMap(), byteArrayOf()) }
            assertEquals(Codes.ALREADY_EXISTS, failure.code, name)
            assertNull(failure.status, name)
        }
    }

    @Test fun platformHttpClientEchoesWithGetAndPost() = peerTest {
        assertContentEquals(byteArrayOf(4, 5), plain.httpCall("${peerUrl()}/api/peer.Transport/Echo", "POST", byteArrayOf(4, 5), mapOf("Content-Type" to "application/octet-stream")))
        assertEquals("false", plain.httpCall("${peerUrl()}/started?id=never", "GET", byteArrayOf(), emptyMap()).decodeToString())
        val failure = assertFailsWith<RpcResponseException> { plain.httpCall("${peerUrl()}/api/peer.Transport/Error", "POST", byteArrayOf(), emptyMap()) }
        assertEquals(Codes.ALREADY_EXISTS, failure.code)
    }

    @Test fun ticketProviderIsNeverCalledOnUnary() = peerTest {
        var calls = 0
        val client = HttpRpcClient(peerUrl(), false, StreamTicketProvider { calls++; "ticket" }, "ticket")
        assertContentEquals(byteArrayOf(3), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(3)).data)
        assertEquals(0, calls)
        assertEquals("", peerQuery("handshakequery", "never-streamed"))
    }

    @Test fun cancellingTheCallerCancelsTheRequestAndTheClientKeepsWorking() = peerTest {
        val client = HttpRpcClient(peerUrl())
        val solo = launch { HttpRpcClient(peerUrl()).unaryCall(method("Hang", "common-cancel-solo"), emptyMap(), byteArrayOf(1)) }
        awaitFlag("started", "common-cancel-solo")
        solo.cancelAndJoin()
        awaitFlag("cancelled", "common-cancel-solo")
        val call = launch { client.unaryCall(method("Hang", "common-cancel"), emptyMap(), byteArrayOf(1)) }
        awaitFlag("started", "common-cancel")
        val other = async { client.unaryCall(method("Hang", "common-cancel-other"), emptyMap(), byteArrayOf(2)) }
        awaitFlag("started", "common-cancel-other")
        call.cancelAndJoin()
        // The unrelated in-flight call is left alone and the client still serves new calls (the cancelled transfer may
        // only be aborted once a shared engine is idle, so its flag is awaited last).
        assertContentEquals(byteArrayOf(5), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(5)).data)
        assertFalse(flag("cancelled", "common-cancel-other"))
        other.cancelAndJoin()
        awaitFlag("cancelled", "common-cancel")
        awaitFlag("cancelled", "common-cancel-other")
    }

    @Test fun cancellingPlainHttpCancelsTheRequest() = peerTest {
        val job = launch { plain.httpCall("${peerUrl()}/api/peer.Transport/Hang?id=${uid("common-http-cancel")}", "POST", byteArrayOf(1), emptyMap()) }
        awaitFlag("started", "common-http-cancel")
        withTimeout(1_000) { job.cancelAndJoin() }
        awaitFlag("cancelled", "common-http-cancel")
    }

    @Test fun nonPositiveTimeoutIsRejected() {
        assertFailsWith<IllegalArgumentException> { HttpRpcClient(peerUrl(), false, 0) }
        assertFailsWith<IllegalArgumentException> { HttpRpcClient(peerUrl(), false, -5) }
    }

    @Test fun closeRejectsNewCalls() = peerTest {
        val client = HttpRpcClient(peerUrl())
        assertContentEquals(byteArrayOf(1), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(1)).data)
        client.close()
        assertEquals(Codes.CANCELLED, assertFailsWith<RpcResponseException> { client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(1)) }.code)
        client.closeAndJoin()
    }

    @Test fun closeAndJoinCancelsAndDrainsAnInFlightCall() = peerTest {
        val client = HttpRpcClient(peerUrl())
        val call = async { runCatching { client.unaryCall(method("Hang", "common-join"), emptyMap(), byteArrayOf(1)) } }
        awaitFlag("started", "common-join")
        client.closeAndJoin()
        assertNotNull(call.await().exceptionOrNull())
        awaitFlag("cancelled", "common-join")
    }

    @Test fun closeWhileCallsAreInFlightCancelsThemAndLaterCallsFail() = peerTest {
        val client = HttpRpcClient(peerUrl())
        val call = async { runCatching { client.unaryCall(method("Hang", "common-close"), emptyMap(), byteArrayOf(1)) } }
        awaitFlag("started", "common-close")
        client.close()
        assertNotNull(call.await().exceptionOrNull())
        awaitFlag("cancelled", "common-close")
        assertFailsWith<RpcResponseException> { client.unaryCall(method("Echo"), emptyMap(), byteArrayOf()) }
    }
}
