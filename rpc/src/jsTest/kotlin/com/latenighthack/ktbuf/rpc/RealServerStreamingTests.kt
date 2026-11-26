package com.latenighthack.ktbuf.rpc
import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServiceRpc
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

internal fun strictServerUrl(): String {
    val value = if (isNode) js("process.env.KTBUF_SERVER_URL") else js("window.__karma__.config.originalArgs[1]")
    return value as? String ?: error("Missing strict server URL")
}

/** Real generated client + HttpRpcClient against a real ktbuf Ktor server that rejects upgrades lacking ktbuf.stream.v1. */
class RealServerStreamingTests {
    @Test fun serverStreamingAgainstAServerRequiringTheSubprotocolDeliversEveryResponse() = runTest(timeout = 8.seconds) {
        withContext(Dispatchers.Default) {
            val client = ConformanceServiceRpc(HttpRpcClient(strictServerUrl()))
            val responses = client.serverStream(AllTypes(fInt32 = 10)).toList()
            assertEquals(listOf(11, 12, 13), responses.map { it.fInt32 })
        }
    }
    @Test fun unaryAgainstTheStrictServerRoundTrips() = runTest(timeout = 8.seconds) {
        withContext(Dispatchers.Default) {
            val client = ConformanceServiceRpc(HttpRpcClient(strictServerUrl()))
            assertEquals(42, client.unary(AllTypes(fInt32 = 21)).fInt32)
        }
    }
}
