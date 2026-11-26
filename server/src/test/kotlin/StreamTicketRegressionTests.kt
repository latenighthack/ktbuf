import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServer
import com.latenighthack.ktbuf.conformance.v1.ConformanceServiceRpc
import com.latenighthack.ktbuf.net.DEFAULT_STREAM_TICKET_PARAMETER
import com.latenighthack.ktbuf.net.GrpcRequestContext
import com.latenighthack.ktbuf.net.StreamControlEvent
import com.latenighthack.ktbuf.net.StreamTicketProvider
import com.latenighthack.ktbuf.rpc.HttpRpcClient
import com.latenighthack.ktbuf.server.serveAll
import com.latenighthack.ktbuf.server.streamTicket
import com.latenighthack.ktbuf.test.server.TestServer
import io.ktor.server.routing.routing
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StreamTicketRegressionTests {
    private class TicketEcho(val seen: MutableList<String?>) : ConformanceServer by ConformanceTestServer(frameCount = 1) {
        override fun serverStream(context: GrpcRequestContext, request: AllTypes): Flow<StreamControlEvent<AllTypes>> {
            seen.add(context.streamTicket())
            return ConformanceTestServer(frameCount = 1).serverStream(context, request)
        }
    }

    @Test fun serverReadsTheTicketSentByTheClient() = runBlocking<Unit> {
        val seen = mutableListOf<String?>()
        val server = TestServer()
        server.start { routing { serveAll(TicketEcho(seen), ConformanceServer.Descriptor) } }
        try {
            var next = 0
            val client = ConformanceServiceRpc(HttpRpcClient(server.serverUrl, false, StreamTicketProvider { "t${++next}" }))
            client.serverStream(AllTypes(fInt32 = 1)).toList()
            client.serverStream(AllTypes(fInt32 = 1)).toList()
            ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).serverStream(AllTypes(fInt32 = 1)).toList()
            assertEquals(listOf<String?>("t1", "t2", null), seen)
        } finally { server.stop() }
    }

    @Test fun streamTicketHonoursACustomParameterName() {
        val context = GrpcRequestContext("/", emptyMap(), mapOf("tk" to "v", DEFAULT_STREAM_TICKET_PARAMETER to "d"), emptyMap(), ConformanceServer.Descriptor, ConformanceServer.Descriptor.methods.first())
        assertEquals("v", context.streamTicket("tk"))
        assertEquals("d", context.streamTicket())
        assertNull(context.streamTicket("other"))
    }
}
