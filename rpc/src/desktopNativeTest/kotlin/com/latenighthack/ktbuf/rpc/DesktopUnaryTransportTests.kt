package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.proto.rpcHeader
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.*
import kotlin.time.TimeSource

@OptIn(ExperimentalForeignApi::class)
class DesktopUnaryTransportTests {
    private val peer: String get() = checkNotNull(getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }.toKString()
    private fun method(name: String, vararg params: Pair<String, String>) = RpcMethodSpecifier("peer", "Transport", name, mapOf(*params))
    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { coroutineScope { block() } } }
    private val plain = PlatformHttpClient()

    private suspend fun flag(kind: String, id: String): Boolean =
        plain.httpCall("$peer/$kind?id=$id", "GET", byteArrayOf(), emptyMap()).decodeToString() == "true"
    private suspend fun awaitFlag(kind: String, id: String) = withTimeout(5_000) { while (!flag(kind, id)) delay(20) }

    @Test fun echoRoundTripSendsProtoContentTypeAndCallerHeaders() = run {
        val response = HttpRpcClient(peer).unaryCall(method("Echo"), mapOf("X-Caller" to "me"), byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), response.data)
        assertContentEquals(byteArrayOf(), HttpRpcClient(peer).unaryCall(method("Echo"), emptyMap(), byteArrayOf()).data)
    }

    @Test fun apiGatewayPathIsUsed() = run {
        val response = HttpRpcClient(peer, true).unaryCall(method("Echo"), emptyMap(), byteArrayOf(9))
        assertContentEquals(byteArrayOf(9), response.data)
    }

    @Test fun responseHeadersKeepColonsRepeatsAndEmptyValues() = run {
        val response = HttpRpcClient(peer).unaryCall(method("Headers"), emptyMap(), byteArrayOf(1))
        assertEquals("value:with:colons", response.headers.rpcHeader("X-COLON"))
        assertEquals("first, second", response.headers.rpcHeader("x-repeat"))
        assertEquals("", response.headers.rpcHeader("x-empty"))
        assertFalse(response.headers.containsKey(""))
        assertTrue(response.headers.keys.all { it == it.lowercase() })
    }

    @Test fun httpErrorCarriesStatusAndDetails() = run {
        val failure = assertFailsWith<RpcResponseException> { HttpRpcClient(peer).unaryCall(method("Error"), emptyMap(), byteArrayOf()) }
        assertEquals(Codes.ALREADY_EXISTS, failure.code)
        assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
    }

    @Test fun mismatchedMalformedAndGarbageDetailsAreDropped() = run {
        for (name in listOf("MismatchedDetails", "MalformedDetails", "GarbageDetails")) {
            val failure = assertFailsWith<RpcResponseException>(name) { HttpRpcClient(peer).unaryCall(method(name), emptyMap(), byteArrayOf()) }
            assertEquals(Codes.ALREADY_EXISTS, failure.code, name)
            assertNull(failure.status, name)
        }
    }

    @Test fun connectionRefusedIsUnavailable() = run {
        val failure = assertFailsWith<RpcResponseException> { HttpRpcClient("127.0.0.1:1").unaryCall(method("Echo"), emptyMap(), byteArrayOf()) }
        assertEquals(Codes.UNAVAILABLE, failure.code)
        val http = assertFailsWith<RpcResponseException> { PlatformHttpClient().httpCall("http://127.0.0.1:1/x", "POST", byteArrayOf(), emptyMap()) }
        assertEquals(Codes.UNAVAILABLE, http.code)
    }

    @Test fun callTimeoutFailsWithClientTimeoutAndCancelsTheRequest() = run {
        val id = "desktop-timeout"
        val started = TimeSource.Monotonic.markNow()
        val failure = assertFailsWith<RpcResponseException> {
            HttpRpcClient(peer, false, 300).unaryCall(method("Hang", "id" to id), emptyMap(), byteArrayOf(1))
        }
        assertEquals(Codes.CLIENT_TIMEOUT, failure.code)
        assertTrue(started.elapsedNow().inWholeMilliseconds < 2_500)
        awaitFlag("cancelled", id)
    }

    @Test fun cancellingTheCallerCancelsTheRequestAndTheClientKeepsWorking() = run {
        val id = "desktop-cancel"
        val client = HttpRpcClient(peer)
        val solo = launch(Dispatchers.Default) { HttpRpcClient(peer).unaryCall(method("Hang", "id" to "desktop-cancel-solo"), emptyMap(), byteArrayOf(1)) }
        awaitFlag("started", "desktop-cancel-solo")
        solo.cancelAndJoin()
        awaitFlag("cancelled", "desktop-cancel-solo")
        val call = launch(Dispatchers.Default) { client.unaryCall(method("Hang", "id" to id), emptyMap(), byteArrayOf(1)) }
        awaitFlag("started", id)
        val other = async(Dispatchers.Default) { client.unaryCall(method("Hang", "id" to "desktop-cancel-other"), emptyMap(), byteArrayOf(2)) }
        awaitFlag("started", "desktop-cancel-other")
        call.cancelAndJoin()
        // The unrelated in-flight call is left alone (the cancelled transfer is aborted once the shared engine is idle).
        assertContentEquals(byteArrayOf(5), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(5)).data)
        assertFalse(flag("cancelled", "desktop-cancel-other"))
        other.cancelAndJoin()
        awaitFlag("cancelled", id)
        awaitFlag("cancelled", "desktop-cancel-other")
    }

    @Test fun nonPositiveTimeoutIsRejected() {
        assertFailsWith<IllegalArgumentException> { HttpRpcClient(peer, false, 0) }
        assertFailsWith<IllegalArgumentException> { HttpRpcClient(peer, false, -5) }
    }

    @Test fun closeRejectsNewCalls() = run {
        val client = HttpRpcClient(peer)
        assertContentEquals(byteArrayOf(1), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(1)).data)
        client.close()
        assertEquals(Codes.CANCELLED, assertFailsWith<RpcResponseException> { client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(1)) }.code)
        client.closeAndJoin()
    }

    @Test fun closeAndJoinCancelsAndDrainsAnInFlightCall() = run {
        val id = "desktop-join"
        val client = HttpRpcClient(peer)
        val call = async(Dispatchers.Default) { runCatching { client.unaryCall(method("Hang", "id" to id), emptyMap(), byteArrayOf(1)) } }
        awaitFlag("started", id)
        client.closeAndJoin()
        assertNotNull(call.await().exceptionOrNull())
        awaitFlag("cancelled", id)
    }

    @Test fun closeWhileCallsAreInFlightCancelsThemAndLaterCallsFail() = run {
        val id = "desktop-close"
        val client = HttpRpcClient(peer)
        val call = async(Dispatchers.Default) { runCatching { client.unaryCall(method("Hang", "id" to id), emptyMap(), byteArrayOf(1)) } }
        awaitFlag("started", id)
        client.close()
        assertNotNull(call.await().exceptionOrNull())
        awaitFlag("cancelled", id)
        assertFailsWith<RpcResponseException> { client.unaryCall(method("Echo"), emptyMap(), byteArrayOf()) }
    }

    @Test fun platformHttpClientEchoesWithGetAndPost() = run {
        assertContentEquals(byteArrayOf(4, 5), plain.httpCall("$peer/api/peer.Transport/Echo", "POST", byteArrayOf(4, 5), mapOf("Content-Type" to "application/octet-stream")))
        assertEquals("false", plain.httpCall("$peer/started?id=never", "GET", byteArrayOf(), emptyMap()).decodeToString())
        val failure = assertFailsWith<RpcResponseException> { plain.httpCall("$peer/api/peer.Transport/Error", "POST", byteArrayOf(), emptyMap()) }
        assertEquals(Codes.ALREADY_EXISTS, failure.code)
    }

    @Test fun ticketProviderIsNeverCalledOnUnary() = run {
        var calls = 0
        val client = HttpRpcClient(peer, false, StreamTicketProvider { calls++; "ticket" }, "ticket")
        assertContentEquals(byteArrayOf(3), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(3)).data)
        assertEquals(0, calls)
    }
}
