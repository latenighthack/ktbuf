import com.latenighthack.ktbuf.conformance.v1.ConformanceServer
import com.latenighthack.ktbuf.net.RPC_STREAM_PROTOCOL
import com.latenighthack.ktbuf.proto.RPC_STATUS_HEADER
import com.latenighthack.ktbuf.server.defaultServer
import com.latenighthack.ktbuf.server.serveAll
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
            exposeHeader(RPC_STATUS_HEADER)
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
        routing { serveAll(ConformanceTestServer(frameCount = 3), ConformanceServer.Descriptor) }
    }
    println("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}")
    System.out.flush()
    try { awaitCancellation() } finally { server.stop() }
}
