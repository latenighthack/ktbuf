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

/** Desktop-specific unary behaviour (client timeout code, connect failure code). Shared behaviour is in commonTest/peer. */
@OptIn(ExperimentalForeignApi::class)
class DesktopUnaryTransportTests {
    private val peer: String get() = checkNotNull(getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }.toKString()
    private fun method(name: String, vararg params: Pair<String, String>) = RpcMethodSpecifier("peer", "Transport", name, mapOf(*params))
    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { coroutineScope { block() } } }
    private val plain = PlatformHttpClient()

    private suspend fun flag(kind: String, id: String): Boolean =
        plain.httpCall("$peer/$kind?id=$id", "GET", byteArrayOf(), emptyMap()).decodeToString() == "true"
    private suspend fun awaitFlag(kind: String, id: String) = withTimeout(5_000) { while (!flag(kind, id)) delay(20) }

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
}
