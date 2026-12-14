import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServiceRpc
import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.net.StreamTicketProvider
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.rpc.HttpRpcClient
import kotlinx.coroutines.Dispatchers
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
            withTimeout(20_000) {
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
