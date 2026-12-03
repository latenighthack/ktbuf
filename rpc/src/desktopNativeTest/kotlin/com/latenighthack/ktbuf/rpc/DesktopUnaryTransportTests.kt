package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.proto.rpcHeader
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import com.latenighthack.ktbuf.rpc.peer.uid
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.*
import kotlin.time.TimeSource

/** Desktop-specific unary behaviour (client timeout code, connect failure code). Shared behaviour is in commonTest/peer. */
@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
class DesktopUnaryTransportTests {
    // Linux (Curl) aborts a cancelled request only by closing its engine, once the engine's other calls have ended. On Windows
    // each request is aborted by itself the moment its call is cancelled (see WinHttpUnaryTransport).
    private val abortsOnlyWithTheEngine = Platform.osFamily == OsFamily.LINUX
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
        // The shared engine must not report the refused connection against the next, unrelated call.
        repeat(5) { assertEquals("false", PlatformHttpClient().httpCall("$peer/started?id=never", "GET", byteArrayOf(), emptyMap()).decodeToString()) }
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

    // PlatformHttpClient instances share one recycled engine (see SharedPlatformHttpEngine).
    private fun hangUrl(id: String) = "$peer/api/peer.Transport/Hang?id=$id"
    private suspend fun hang(client: PlatformHttpClient, id: String, body: Byte) =
        client.httpCall(hangUrl(id), "POST", byteArrayOf(body), emptyMap())

    @Test fun cancelledPlatformCallFailsImmediatelyAndTheRequestIsAbortedPromptly() = run {
        val id = uid("pc-solo")
        val call = async { runCatching { hang(PlatformHttpClient(), id, 1) } }
        awaitFlag("started", id)
        val mark = TimeSource.Monotonic.markNow()
        call.cancel()
        call.join()
        assertTrue(mark.elapsedNow().inWholeMilliseconds < 300, "caller sees cancellation at once")
        // Only call on its engine: the retired engine is closed after about 250-500 ms, which drops the connection.
        awaitFlag("cancelled", id)
        assertTrue(mark.elapsedNow().inWholeMilliseconds < 2_500, "server saw the disconnect in ${mark.elapsedNow()}")
        // Later calls (any instance) use a fresh engine.
        assertContentEquals(byteArrayOf(9), PlatformHttpClient().httpCall("$peer/api/peer.Transport/Echo", "POST", byteArrayOf(9), emptyMap()))
    }

    @Test fun timedOutPlatformCallBehavesLikeACancelledOne() = run {
        val id = uid("pc-timeout")
        val mark = TimeSource.Monotonic.markNow()
        assertFailsWith<TimeoutCancellationException> { withTimeout(300) { hang(PlatformHttpClient(), id, 1) } }
        assertTrue(mark.elapsedNow().inWholeMilliseconds < 1_000)
        awaitFlag("cancelled", id)
    }

    @Test fun cancellingOneInstanceLeavesAnotherInstancesInFlightCallRunning() = run {
        val staleId = uid("pc-stale"); val otherId = uid("pc-other")
        val stale = async { runCatching { hang(PlatformHttpClient(), staleId, 1) } }
        awaitFlag("started", staleId)
        val other = async { hang(PlatformHttpClient(), otherId, 2) }
        awaitFlag("started", otherId)
        stale.cancel(); stale.join()
        // A fresh engine serves new calls immediately, while the retired one waits for `other`.
        assertContentEquals(byteArrayOf(5), PlatformHttpClient().httpCall("$peer/api/peer.Transport/Echo", "POST", byteArrayOf(5), emptyMap()))
        if (abortsOnlyWithTheEngine) {
            delay(900)
            assertFalse(flag("cancelled", staleId), "stale transfer is aborted only when the other in-flight call has finished")
        } else {
            awaitFlag("cancelled", staleId)
        }
        assertFalse(flag("cancelled", otherId))
        // The other call is not aborted: it completes normally with its own response.
        assertContentEquals(byteArrayOf(2), other.await())
    }

    @Test fun cancellingTheLastInFlightCallOnARetiredEngineAbortsBothRequests() = run {
        val staleId = uid("pc-stale2"); val otherId = uid("pc-other2")
        val stale = async { runCatching { hang(PlatformHttpClient(), staleId, 1) } }
        awaitFlag("started", staleId)
        val other = async { runCatching { hang(PlatformHttpClient(), otherId, 2) } }
        awaitFlag("started", otherId)
        stale.cancel(); stale.join()
        if (abortsOnlyWithTheEngine) {
            delay(300)
            assertFalse(flag("cancelled", staleId))
        } else {
            awaitFlag("cancelled", staleId)
            assertFalse(flag("cancelled", otherId))
        }
        other.cancel(); other.join()
        awaitFlag("cancelled", staleId)
        awaitFlag("cancelled", otherId)
    }
}
