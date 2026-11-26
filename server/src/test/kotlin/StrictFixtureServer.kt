import com.latenighthack.ktbuf.ProtobufLimits
import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServer
import com.latenighthack.ktbuf.net.GrpcRequestContext
import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.net.StreamControlEvent
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.proto.rpcHeader
import com.latenighthack.ktbuf.wkt.ErrorInfo
import com.latenighthack.ktbuf.wkt.ProtoAny
import com.latenighthack.ktbuf.wkt.RpcStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import com.latenighthack.ktbuf.net.RPC_STREAM_PROTOCOL
import com.latenighthack.ktbuf.server.defaultServer
import com.latenighthack.ktbuf.server.serveAll
import com.latenighthack.ktbuf.server.streamTicket
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

/**
 * Runnable fixture for the JS (browser and Node) transport tests: a real ktbuf Ktor server hosting
 * the generated Conformance service through the production [serveAll].
 *
 * With `--strict`, any WebSocket upgrade that does not offer the `ktbuf.stream.v1` subprotocol is
 * rejected with HTTP 400 before upgrading, so a client that omits it cannot pass by accident.
 * Production routes are untouched; strictness is purely an interceptor installed here.
 *
 * Binds 127.0.0.1 on an ephemeral port and prints `http://127.0.0.1:<port>` as its first stdout line.
 */
fun main(args: Array<String>): Unit = runBlocking {
    val strict = "--strict" in args
    val server = defaultServer(config = { connector { host = "127.0.0.1"; port = 0 } }) {
        install(CORS) {
            anyHost()
            allowMethod(HttpMethod.Options)
            allowMethod(HttpMethod.Post)
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.Authorization)
            allowHeader("x-caller")
            // No exposeHeader here: the production server must expose its status headers itself.
        }
        if (strict) {
            intercept(ApplicationCallPipeline.Plugins) {
                val upgrade = call.request.header(HttpHeaders.Upgrade)?.equals("websocket", ignoreCase = true) == true
                if (upgrade) {
                    val offered = call.request.header(HttpHeaders.SecWebSocketProtocol).orEmpty()
                        .split(',').map { it.trim() }
                    if (RPC_STREAM_PROTOCOL !in offered) {
                        call.respondText("WebSocket upgrade must offer $RPC_STREAM_PROTOCOL", status = HttpStatusCode.BadRequest)
                        finish()
                    }
                }
            }
        }
        routing {
            val processor = { context: GrpcRequestContext ->
                if (context.headers.rpcHeader(DETAILS_REJECT_HEADER) != null || context.streamTicket() == DETAILS_REJECT_TICKET) throw detailsException(Codes.UNAUTHENTICATED)
                context
            }
            // Default mode: the failure arrives as an upgraded socket closed with 4000 + code and a status marker.
            serveAll(DetailsConformanceServer(), ConformanceServer.Descriptor, processor)
            // Opt-in mode, as a separate service name on the same fixture: the handshake itself is rejected over HTTP.
            serveAll(DetailsConformanceServer(), ConformanceServer.Descriptor.copy(serviceName = REJECTING_SERVICE), ProtobufLimits(), true, processor)
        }
    }
    println("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}")
    System.out.flush()
    try { awaitCancellation() } finally { server.stop() }
}

/** A request whose `fString` equals this makes the fixture fail with [detailsException]. */
const val DETAILS_TRIGGER = "details"

/** A handshake carrying this header is rejected by the fixture's context processor with details. */
/** The same service under another name, served with `rejectStreamingHandshakes = true`. */
const val REJECTING_SERVICE = "ConformanceRejecting"

/** A stream ticket with this value rejects too: browsers cannot send custom handshake headers. */
const val DETAILS_REJECT_TICKET = "reject"

const val DETAILS_REJECT_HEADER = "x-reject"

/** Same bytes as `StatusGoldens.StatusWithErrorInfo` but with the code of the failing call. */
fun detailsStatus(code: Codes) = RpcStatus(
    code.value, "owner mismatch",
    listOf(ProtoAny("type.googleapis.com/google.rpc.ErrorInfo", ErrorInfo("OWNER_MISMATCH", "basket.example", mapOf("b" to "2", "a" to "1")).encode()))
)

fun detailsException(code: Codes = Codes.FAILED_PRECONDITION) =
    RpcResponseException("", "POST", code, "owner mismatch", status = detailsStatus(code))

class DetailsConformanceServer(private val inner: ConformanceServer = ConformanceTestServer(frameCount = 3)) : ConformanceServer by inner {
    override suspend fun unary(context: GrpcRequestContext, request: AllTypes): AllTypes {
        if (request.fString == DETAILS_TRIGGER) throw detailsException()
        return inner.unary(context, request)
    }

    override fun serverStream(context: GrpcRequestContext, request: AllTypes): Flow<StreamControlEvent<AllTypes>> =
        if (request.fString == DETAILS_TRIGGER) flow { throw detailsException() } else inner.serverStream(context, request)
}
