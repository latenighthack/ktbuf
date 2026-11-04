import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServer
import com.latenighthack.ktbuf.conformance.v1.toByteArray
import com.latenighthack.ktbuf.net.RPC_STREAM_PROTOCOL
import com.latenighthack.ktbuf.net.rpcHttpBaseUrl
import com.latenighthack.ktbuf.server.serveAll
import com.latenighthack.ktbuf.test.server.TestServer
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// Browsers fail a WebSocket handshake when an offered subprotocol isn't selected, and the browser
// client always offers one. OkHttp tolerates the omission, so typed JVM round trips can't catch it.
class SubprotocolNegotiationRegressionTests {
    private class Handshake(val selectedProtocol: String?, val messageCount: Int)

    private suspend fun handshake(serverUrl: String, method: String, offered: String?): Handshake {
        val descriptor = ConformanceServer.Descriptor
        val path = "/api/${descriptor.packageName}.${descriptor.serviceName}/$method"
        val request = Request.Builder().url("${rpcHttpBaseUrl(serverUrl)}$path")
        if (offered != null) request.header("Sec-WebSocket-Protocol", offered)

        val selected = CompletableDeferred<String?>()
        val finished = CompletableDeferred<Int>()
        var messages = 0
        val client = OkHttpClient()
        val socket = client.newWebSocket(request.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                selected.complete(response.header("Sec-WebSocket-Protocol"))
                webSocket.send(AllTypes(fInt32 = 1).toByteArray().toByteString())
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { messages += 1 }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                finished.complete(messages)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                selected.completeExceptionally(t)
                finished.completeExceptionally(t)
            }
        })
        try {
            return withContext(Dispatchers.Default) {
                withTimeout(5_000) { Handshake(selected.await(), finished.await()) }
            }
        } finally {
            socket.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun withConformanceServer(block: suspend (String) -> Unit) = runBlocking<Unit> {
        val server = TestServer()
        server.start { routing { serveAll(ConformanceTestServer(frameCount = 3), ConformanceServer.Descriptor) } }
        try { block(server.serverUrl) } finally { server.stop() }
    }

    @Test fun serverStreamingSelectsTheOfferedSubprotocol() = withConformanceServer { url ->
        val result = handshake(url, "ServerStream", RPC_STREAM_PROTOCOL)
        assertEquals(RPC_STREAM_PROTOCOL, result.selectedProtocol)
        assertEquals(3, result.messageCount)
    }

    @Test fun serverStreamingStillServesPeersOfferingNoSubprotocol() = withConformanceServer { url ->
        val result = handshake(url, "ServerStream", null)
        assertNull(result.selectedProtocol)
        assertEquals(3, result.messageCount)
    }
}
