import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServiceRpc
import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.net.StreamTicketProvider
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.rpc.HttpRpcClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GoTransportInteropTests {
    @Test fun generatedKotlinClientCallsGeneratedGoService() = runBlocking {
        val binary = System.getenv("KTBUF_GO_CONFORMANCE")
        assumeTrue("Run scripts/test-go-interop.sh to build the Go fixture", !binary.isNullOrBlank())
        val process = ProcessBuilder(checkNotNull(binary)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            withTimeout(90_000) {
                val baseUrl = withContext(Dispatchers.IO) {
                    checkNotNull(process.inputStream.bufferedReader().readLine()) { "Go server exited before startup" }
                }
                val first = AllTypes(fInt32 = 21, fString = "héllo 世界", fBytes = byteArrayOf(0, -1))
                val second = AllTypes(fInt32 = 3)
                for (gateway in listOf(false, true)) {
                    val service = ConformanceServiceRpc(HttpRpcClient(baseUrl, gateway))
                    assertEquals(first, service.unary(first))
                    assertEquals(listOf(22, 23, 24), service.serverStream(first).toList().map { it.fInt32 })
                    assertEquals(24, service.clientStream(flowOf(first, second)).fInt32)
                    assertEquals(0, service.clientStream(emptyFlow()).fInt32)
                    assertEquals(listOf(first, second), service.bidi(flowOf(first, second)).toList())
                    assertEquals(emptyList(), service.bidi(emptyFlow()).toList())
                    val details = AllTypes(fString = "details")
                    val unaryError = assertFailsWith<RpcResponseException> { service.unary(details) }
                    val streamError = assertFailsWith<RpcResponseException> { service.serverStream(details).toList() }
                    for (failure in listOf(unaryError, streamError)) {
                        assertEquals(Codes.FAILED_PRECONDITION, failure.code)
                        assertEquals("GO_CONFORMANCE", failure.errorInfo?.reason)
                    }
                }
                // Flow control in both directions: bursts far beyond the 64-frame queues, slow consumers, no failures.
                val flow = ConformanceServiceRpc(HttpRpcClient(baseUrl, false))
                val burst = 2000
                var expected = 1
                flow.serverStream(AllTypes(fInt32 = burst, fString = "burst", fBytes = ByteArray(256))).collect {
                    if (expected == 1) delay(300) // Let the burst back up behind the client's flow control.
                    assertEquals(expected++, it.fInt32)
                    if (it.fInt32 % 64 == 0) delay(2)
                }
                assertEquals(burst + 1, expected)
                val requests = kotlinx.coroutines.flow.flow { for (i in 1..burst) emit(AllTypes(fInt32 = i, fString = "slow")) }
                assertEquals(burst * (burst + 1) / 2, flow.clientStream(requests).fInt32)
                val echoed = flow.bidi(kotlinx.coroutines.flow.flow { for (i in 1..burst) emit(AllTypes(fInt32 = i)) })
                    .toList().map { it.fInt32 }
                assertEquals((1..burst).toList(), echoed)
                // Large frames: more than the client's 16 MiB inbound budget and the server's 32 MiB pending budget.
                var large = 0
                flow.serverStream(AllTypes(fInt32 = 24, fString = "burst", fBytes = ByteArray(1024 * 1024))).collect {
                    if (large == 0) delay(300)
                    assertEquals(++large, it.fInt32)
                }
                assertEquals(24, large)
                val largeRequests = kotlinx.coroutines.flow.flow { for (i in 1..40) emit(AllTypes(fInt32 = i, fString = "slow", fBytes = ByteArray(1024 * 1024))) }
                assertEquals(40 * 41 / 2, flow.clientStream(largeRequests).fInt32)
                val ticketClient = HttpRpcClient(baseUrl, false, StreamTicketProvider { "reject" }, "ktbuf-ticket")
                val authFailure = assertFailsWith<RpcResponseException> {
                    ConformanceServiceRpc(ticketClient).serverStream(first).toList()
                }
                assertEquals(Codes.UNAUTHENTICATED, authFailure.code)
                assertEquals("GO_CONFORMANCE", authFailure.errorInfo?.reason)
            }
        } finally {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
            process.inputStream.close()
        }
    }
}
