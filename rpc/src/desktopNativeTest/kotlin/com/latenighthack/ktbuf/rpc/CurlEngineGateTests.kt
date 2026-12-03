package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.desktopEngine
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.websocket.Frame
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Gate for building the desktop transport on the Ktor Curl engine (KTOR-8259 et al). */
@OptIn(ExperimentalForeignApi::class)
class CurlEngineGateTests {
    private val peer: String get() = checkNotNull(getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }.toKString()
    private val wsBase: String get() = peer.replaceFirst("http://", "ws://")
    private fun client() = HttpClient(desktopEngine()) { install(WebSockets) }

    private suspend fun HttpClient.open(path: String): DefaultClientWebSocketSession =
        webSocketSession("$wsBase$path") { header(HttpHeaders.SecWebSocketProtocol, "ktbuf.stream.v1") }

    private suspend fun DefaultClientWebSocketSession.echo(payload: ByteArray) {
        outgoing.send(Frame.Binary(true, payload))
        val frame = incoming.receive()
        assertTrue(frame is Frame.Binary, "expected binary frame, got $frame")
        assertContentEquals(payload, frame.data)
    }

    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60_000) { coroutineScope { block() } } }

    @Test
    fun streamStaysAliveDuringConcurrentUnaryCalls() = run {
        val http = client()
        try {
            val ws = http.open("/Stream?id=gate1")
            assertEquals("ktbuf.stream.v1", ws.call.response.headers[HttpHeaders.SecWebSocketProtocol])
            ws.echo(byteArrayOf(1, 2, 3))
            val unary = (0 until 50).map { i ->
                async {
                    val body = ByteArray(32) { (it + i).toByte() }
                    val response = http.post("$peer/Unary") { setBody(body) }.bodyAsBytes()
                    assertContentEquals(body, response)
                }
            }
            // Messages keep flowing while the unary calls are in flight.
            for (i in 0 until 20) ws.echo(byteArrayOf(i.toByte(), 9))
            unary.awaitAll()
            ws.echo(byteArrayOf(7, 7, 7))
            // And a sequential batch of unary calls with the stream still open.
            for (i in 0 until 50) {
                val body = byteArrayOf(i.toByte())
                assertContentEquals(body, http.post("$peer/Unary") { setBody(body) }.bodyAsBytes())
                if (i % 10 == 0) ws.echo(byteArrayOf(i.toByte()))
            }
            ws.echo(byteArrayOf(42))
            ws.close()
        } finally { http.close() }
    }

    @Test
    fun twoStreamsOnOneClient() = run {
        val http = client()
        try {
            val a = http.open("/StreamA?id=gate2a")
            val b = http.open("/StreamB?id=gate2b")
            for (i in 0 until 10) {
                a.echo(byteArrayOf(1, i.toByte()))
                b.echo(byteArrayOf(2, i.toByte()))
            }
            a.close(); b.close()
        } finally { http.close() }
    }

    @Test
    fun halfCloseAndEmptyFrame() = run {
        val http = client()
        try {
            val ws = http.open("/Half?id=gate3")
            ws.echo(ByteArray(0))
            ws.echo(byteArrayOf(5))
            ws.outgoing.send(Frame.Text("ktbuf.requests.end"))
            // Ktor's DefaultClientWebSocketSession surfaces Close by closing incoming and completing closeReason.
            val next = ws.incoming.receiveCatching()
            assertTrue(next.isClosed, "expected incoming to close after peer close, got ")
            assertEquals(CloseReason.Codes.NORMAL.code, ws.closeReason.await()?.code)
        } finally { http.close() }
    }

}
