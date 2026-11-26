import com.latenighthack.ktbuf.ProtobufLimits
import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServer
import com.latenighthack.ktbuf.conformance.v1.ConformanceServiceRpc
import com.latenighthack.ktbuf.conformance.v1.toByteArray
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.*
import com.latenighthack.ktbuf.rpc.HttpRpcClient
import com.latenighthack.ktbuf.server.serveAll
import com.latenighthack.ktbuf.test.server.TestServer
import com.latenighthack.ktbuf.wkt.RpcStatus
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

class StatusDetailsRegressionTests {
    private fun withServer(setup: Routing.() -> Unit, block: suspend (TestServer) -> Unit) = runBlocking<Unit> {
        val server = TestServer()
        server.start { routing(setup) }
        try { withTimeout(20_000) { block(server) } } finally { server.stop() }
    }

    private fun Routing.conformance(server: ConformanceServer = DetailsConformanceServer(), reject: Boolean = false, processor: (GrpcRequestContext) -> GrpcRequestContext = { it }) =
        serveAll(server, ConformanceServer.Descriptor, ProtobufLimits(), reject, processor)

    private fun url(server: TestServer, method: String) = "http://127.0.0.1:${server.port}/api/conformance.v1.Conformance/$method"

    // ---- unary ----

    @Test fun unaryErrorDetailsReachTheTypedClient() = withServer({ conformance() }) { server ->
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).unary(AllTypes(fString = DETAILS_TRIGGER)) }
        assertEquals(Codes.FAILED_PRECONDITION, failure.code)
        assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
        assertEquals("basket.example", failure.errorInfo?.domain)
        assertEquals(mapOf("a" to "1", "b" to "2"), failure.errorInfo?.metadata)
    }

    @Test fun handlerStatusCodeIsOverriddenToMatchTheExceptionCode() = withServer({
        conformance(object : ConformanceServer by DetailsConformanceServer() {
            override suspend fun unary(context: GrpcRequestContext, request: AllTypes): AllTypes =
                throw RpcResponseException("", "POST", Codes.NOT_FOUND, "gone", status = detailsStatus(Codes.INVALID_ARGUMENT))
        })
    }) { server ->
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).unary(AllTypes()) }
        assertEquals(Codes.NOT_FOUND, failure.code)
        assertEquals(Codes.NOT_FOUND.value, failure.status?.code)
        assertEquals("OWNER_MISMATCH", failure.errorInfo?.reason)
    }

    private fun post(server: TestServer, method: String, body: ByteArray): Response =
        OkHttpClient().newCall(Request.Builder().url(url(server, method)).post(body.toRequestBody("application/proto".toMediaType())).build()).execute()

    @Test fun everyUnaryResponsePathExposesBothStatusHeaders() = withServer({
        conformance(object : ConformanceServer by DetailsConformanceServer() {
            override suspend fun unary(context: GrpcRequestContext, request: AllTypes): AllTypes = when (request.fString) {
                "boom" -> error("boom")
                else -> DetailsConformanceServer().unary(context, request)
            }
        })
    }) { server ->
        val cases = mapOf(
            "success" to AllTypes(fInt32 = 1).toByteArray(),
            "details error" to AllTypes(fString = DETAILS_TRIGGER).toByteArray(),
            "internal error" to AllTypes(fString = "boom").toByteArray(),
            "decode error" to byteArrayOf(-128)
        )
        for ((name, body) in cases) {
            val response = withContext(Dispatchers.IO) { post(server, "Unary", body).use { it.headers("Access-Control-Expose-Headers").joinToString(",") to it.code } }
            val exposed = response.first.split(',').map { it.trim().lowercase() }
            assertTrue(RPC_STATUS_HEADER in exposed && RPC_STATUS_DETAILS_HEADER in exposed, "$name (${response.second}) exposed: ${response.first}")
        }
    }

    private fun rawErrorRoute(detailsHeader: String?): Routing.() -> Unit = {
        post("/api/raw.Raw/Fail") {
            call.response.headers.append(RPC_STATUS_HEADER, "6")
            if (detailsHeader != null) call.response.headers.append(RPC_STATUS_DETAILS_HEADER, detailsHeader)
            call.respondText("already there", status = HttpStatusCode.Conflict)
        }
    }

    @Test fun malformedDetailsHeadersDegradeToCodeOnly() {
        val golden9 = "CAkSDm93bmVyIG1pc21hdGNoGlwKKHR5cGUuZ29vZ2xlYXBpcy5jb20vZ29vZ2xlLnJwYy5FcnJvckluZm8SMAoOT1dORVJfTUlTTUFUQ0gSDmJhc2tldC5leGFtcGxlGgYKAWESATEaBgoBYhIBMg"
        for ((name, header) in mapOf("bad base64" to "!!!not-base64!!!", "garbage proto" to "/////w", "code mismatch" to golden9)) {
            withServer(rawErrorRoute(header)) { server ->
                val failure = assertFailsWith<RpcResponseException>(name) { HttpRpcClient(server.serverUrl).unaryCall(RpcMethodSpecifier("raw", "Raw", "Fail"), emptyMap(), byteArrayOf()) }
                assertEquals(Codes.ALREADY_EXISTS, failure.code, name)
                assertNull(failure.status, name)
                assertNull(failure.errorInfo, name)
            }
        }
    }

    // ---- streaming ----

    @Test fun serverStreamingErrorDetailsReachTheClient() = withServer({ conformance() }) { server ->
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).serverStream(AllTypes(fString = DETAILS_TRIGGER)).toList() }
        assertEquals(Codes.FAILED_PRECONDITION, failure.code)
        assertEquals("OWNER_MISMATCH", failure.errorInfo?.reason)
        assertEquals("owner mismatch", failure.status?.message)
    }

    private class Frames : WebSocketListener() {
        val events = LinkedBlockingQueue<Any>()
        var selected: String? = null
        override fun onOpen(webSocket: WebSocket, response: Response) {
            selected = response.header("Sec-WebSocket-Protocol")
            webSocket.send(AllTypes(fString = DETAILS_TRIGGER).toByteArray().toByteString())
        }
        override fun onMessage(webSocket: WebSocket, text: String) { events.add("text:$text") }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { events.add("binary") }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { events.add("close:$code"); webSocket.close(1000, null) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { events.add("failure:$t") }
        fun drain(): List<Any> {
            val result = mutableListOf<Any>()
            while (true) {
                val next = events.poll(5, TimeUnit.SECONDS) ?: error("timed out, saw $result")
                result += next
                if (next.toString().startsWith("close:") || next.toString().startsWith("failure:")) return result
            }
        }
    }

    private fun rawStream(server: TestServer, offered: String): Frames {
        val listener = Frames()
        val client = OkHttpClient()
        client.newWebSocket(Request.Builder().url(url(server, "ServerStream")).header("Sec-WebSocket-Protocol", offered).build(), listener)
        return listener
    }

    @Test fun capabilityOfferedKeepsStreamProtocolAndSendsOneMarkerBeforeTheClose() = withServer({ conformance() }) { server ->
        val frames = withContext(Dispatchers.IO) { rawStream(server, "$RPC_STREAM_PROTOCOL, $RPC_STATUS_DETAILS_PROTOCOL").let { it to it.drain() } }
        assertEquals(RPC_STREAM_PROTOCOL, frames.first.selected)
        val events = frames.second
        assertEquals(2, events.size, "$events")
        val text = (events[0] as String).removePrefix("text:")
        assertEquals("close:${Codes.FAILED_PRECONDITION.toWSCode()}", events[1])
        assertEquals("OWNER_MISMATCH", RpcStatusDetails.decodeMarker(text, Codes.FAILED_PRECONDITION)?.errorInfo()?.reason)
    }

    @Test fun oldClientOfferingOnlyTheStreamProtocolGetsNoTextFrame() = withServer({ conformance() }) { server ->
        val frames = withContext(Dispatchers.IO) { rawStream(server, RPC_STREAM_PROTOCOL).let { it to it.drain() } }
        assertEquals(RPC_STREAM_PROTOCOL, frames.first.selected)
        assertEquals(listOf<Any>("close:${Codes.FAILED_PRECONDITION.toWSCode()}"), frames.second)
    }

    @Test fun clientWithoutSubprotocolGetsNoTextFrame() = withServer({ conformance() }) { server ->
        val listener = Frames()
        withContext(Dispatchers.IO) {
            OkHttpClient().newWebSocket(Request.Builder().url(url(server, "ServerStream")).build(), listener)
            assertEquals(listOf<Any>("close:${Codes.FAILED_PRECONDITION.toWSCode()}"), listener.drain())
        }
        assertNull(listener.selected)
    }

    // ---- handshake rejection ----

    @Test fun contextProcessorRpcFailureClosesWithTheStatusCodeAndMarkerByDefault() = withServer({
        conformance { throw detailsException(Codes.UNAUTHENTICATED) }
    }) { server ->
        val frames = withContext(Dispatchers.IO) { rawStream(server, "$RPC_STREAM_PROTOCOL, $RPC_STATUS_DETAILS_PROTOCOL").let { it to it.drain() } }
        assertEquals(RPC_STREAM_PROTOCOL, frames.first.selected)
        val events = frames.second
        assertEquals(2, events.size, "$events")
        assertEquals("close:4016", events[1])
        assertEquals("OWNER_MISMATCH", RpcStatusDetails.decodeMarker((events[0] as String).removePrefix("text:"), Codes.UNAUTHENTICATED)?.errorInfo()?.reason)

        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).serverStream(AllTypes()).toList() }
        assertEquals(Codes.UNAUTHENTICATED, failure.code)
        assertEquals("OWNER_MISMATCH", failure.errorInfo?.reason)
    }

    @Test fun contextProcessorRpcFailureSendsOnlyTheCloseToAClientOfferingOnlyTheStreamProtocol() = withServer({
        conformance { throw detailsException(Codes.UNAUTHENTICATED) }
    }) { server ->
        val frames = withContext(Dispatchers.IO) { rawStream(server, RPC_STREAM_PROTOCOL).drain() }
        assertEquals(listOf<Any>("close:4016"), frames)
    }

    @Test fun contextProcessorRpcFailureRejectsTheUpgradeWithDetailsWhenOptedIn() = withServer({
        conformance(reject = true) { throw detailsException(Codes.PERMISSION_DENIED) }
    }) { server ->
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).serverStream(AllTypes()).toList() }
        assertEquals(Codes.PERMISSION_DENIED, failure.code)
        assertEquals("OWNER_MISMATCH", failure.errorInfo?.reason)

        val raw = withContext(Dispatchers.IO) {
            OkHttpClient().newCall(Request.Builder().url(url(server, "ServerStream"))
                .header("Connection", "Upgrade").header("Upgrade", "websocket").header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==").build()).execute().use { Triple(it.code, it.header(RPC_STATUS_HEADER), it.header(RPC_STATUS_DETAILS_HEADER)) }
        }
        assertEquals(403, raw.first)
        assertEquals("7", raw.second)
        assertNotNull(RpcStatusDetails.decodeHeader(raw.third, Codes.PERMISSION_DENIED))
    }

    @Test fun nonRpcContextProcessorFailureStillClosesAsInternalAfterUpgrade() = withServer({
        conformance { throw IllegalStateException("broken") }
    }) { server ->
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(server.serverUrl)).serverStream(AllTypes()).toList() }
        assertEquals(Codes.INTERNAL, failure.code)
        assertNull(failure.status)
    }

    // ---- client protocol rules ----

    private fun scriptedStream(frames: suspend DefaultWebSocketServerSession.() -> Unit): Routing.() -> Unit = {
        webSocket("/api/raw.Raw/Script", RPC_STREAM_PROTOCOL) { frames() }
    }

    private suspend fun runScript(server: TestServer): RpcResponseException = assertFailsWith {
        HttpRpcClient(server.serverUrl).serverStreamingCall(RpcMethodSpecifier("raw", "Raw", "Script"), { while (true) receive() }, {})
    }

    private fun marker(code: Codes) = RpcStatusDetails.encodeMarker(detailsStatus(code))!!

    @Test fun markerFollowedByBinaryIsAProtocolError() = withServer(scriptedStream {
        send(Frame.Text(marker(Codes.NOT_FOUND))); send(Frame.Binary(true, byteArrayOf(1))); close(CloseReason(4005, "x"))
    }) { server -> assertEquals(Codes.INVALID_ARGUMENT, runScript(server).code) }

    @Test fun anyOtherTextFrameIsStillAProtocolError() = withServer(scriptedStream {
        send(Frame.Text("hello")); close(CloseReason(4005, "x"))
    }) { server -> assertEquals(Codes.INVALID_ARGUMENT, runScript(server).code) }

    @Test fun twoMarkersAreAProtocolError() = withServer(scriptedStream {
        send(Frame.Text(marker(Codes.NOT_FOUND))); send(Frame.Text(marker(Codes.NOT_FOUND))); close(CloseReason(4005, "x"))
    }) { server -> assertEquals(Codes.INVALID_ARGUMENT, runScript(server).code) }

    @Test fun markerForADifferentCodeDegradesToCodeOnly() = withServer(scriptedStream {
        send(Frame.Text(marker(Codes.INVALID_ARGUMENT))); close(CloseReason(4005, "x"))
    }) { server ->
        val failure = runScript(server)
        assertEquals(Codes.NOT_FOUND, failure.code)
        assertNull(failure.status)
    }

    @Test fun malformedMarkerDegradesToCodeOnly() = withServer(scriptedStream {
        send(Frame.Text("ktbuf.status:!!!")); close(CloseReason(4005, "x"))
    }) { server ->
        val failure = runScript(server)
        assertEquals(Codes.NOT_FOUND, failure.code)
        assertNull(failure.status)
    }
}
