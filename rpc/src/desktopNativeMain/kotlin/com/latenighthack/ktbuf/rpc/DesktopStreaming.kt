package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.ProtobufLimits
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPath
import io.ktor.http.encodeURLQueryComponent
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * WebSocket streaming call for the desktop native targets, mirroring the Apple implementation. [client] must have the
 * Ktor WebSockets plugin installed and is owned by the caller. No Ktor type is exposed by the public API.
 */
internal suspend fun desktopServerStreamingCall(
    client: HttpClient,
    serverPath: String,
    useApiGateway: Boolean,
    streamTicketProvider: StreamTicketProvider?,
    streamTicketParameter: String,
    method: RpcMethodSpecifier,
    headers: Map<String, String>,
    block: suspend RpcServerStream.() -> Unit,
    readyCallback: () -> Unit,
) {
    require(headers.keys.none { it.equals("Sec-WebSocket-Protocol", true) }) { "RPC protocol header is reserved" }
    val base = rpcWebSocketBaseUrl(serverPath)
    val safeUrl = if (useApiGateway) method.toApiGatewayPath(base) else method.toPath(base)
    // Only the handshake request carries the ticket; every error uses the ticket-free URL.
    val target = resolveStreamTarget(method, safeUrl, streamTicketProvider, streamTicketParameter)
    val url = target.safeUrl
    val byteLimit = ProtobufLimits().maxMessageBytes

    val statement = client.prepareRequest(target.url) {
        headers.forEach { (name, value) -> header(name, value) }
        header(HttpHeaders.SecWebSocketProtocol, "$RPC_STREAM_PROTOCOL, $RPC_STATUS_DETAILS_PROTOCOL")
    }
    // Failures raised after the handshake belong to the stream; only earlier ones are engine/handshake failures.
    var upgraded = false
    try {
        statement.execute { response ->
            if (response.status != HttpStatusCode.SwitchingProtocols) throw handshakeRejection(response, url)
            val session = response.body<DefaultClientWebSocketSession>()
            upgraded = true
            try {
                runStream(session, url, target, byteLimit, block, readyCallback)
            } finally {
                response.endCall()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        if (upgraded || e is RpcResponseException) throw e
        throw handshakeFailure(e, target, url)
    }
}

/**
 * Ends the call's engine resources once the stream is over, so that `execute` can return. A no-op where cancelling the
 * session already does that (Curl); on Windows see the actual.
 */
internal expect fun HttpResponse.endCall()

private suspend fun runStream(
    session: DefaultClientWebSocketSession,
    url: String,
    target: StreamTarget,
    byteLimit: Int,
    block: suspend RpcServerStream.() -> Unit,
    readyCallback: () -> Unit,
) {
    fun failure(code: Codes, message: String, cause: Throwable? = null) = RpcResponseException(url, "WS", code, message, cause)
    coroutineScope {
        val selectedProtocol = session.call.response.headers[HttpHeaders.SecWebSocketProtocol]?.trim()
        // The pump waits for room here instead of failing; while it waits it stops pulling `session.incoming`, so Ktor
        // stops reading the socket (Curl and WinHTTP alike) and TCP pushes back on the server.
        val inbound = RpcInboundBuffer(byteLimit.toLong())
        // Written by the pump, read by callers that may run on other threads.
        val statusMarker = AtomicReference<String?>(null)
        val terminal = AtomicReference<Throwable?>(null)

        fun stop(cause: Throwable?) {
            if (cause != null) terminal.compareAndSet(null, cause)
            inbound.close(cause)
        }

        /** Peer-initiated end: Ktor closes `incoming` and completes `closeReason` instead of delivering a Close frame. */
        suspend fun closeOutcome(): Throwable? {
            val reason: CloseReason? = try {
                session.closeReason.await()
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                null
            } catch (e: Throwable) {
                return failure(Codes.UNAVAILABLE, "WebSocket transport failed", sanitized(e, target))
            }
            val status = reason?.let { Status.fromWSCode(it.code.toInt(), it.message) }
                ?: return failure(Codes.UNAVAILABLE, "Socket closed without a close status")
            return if (status.code == Codes.OK) null
            else RpcResponseException(url, "WS", status.code, status.message, null, RpcStatusDetails.decodeMarker(statusMarker.value, status.code))
        }

        val pump = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                for (frame in session.incoming) {
                    when (frame) {
                        is Frame.Text -> {
                            val text = frame.readText()
                            if (statusMarker.value == null && RpcStatusDetails.isMarker(text)) {
                                // One status marker may precede the error close; the next frame must be the close.
                                statusMarker.value = text
                                continue
                            }
                            if (statusMarker.value != null) throw failure(Codes.INVALID_ARGUMENT, "RPC frame after status marker")
                            throw failure(Codes.INVALID_ARGUMENT, "Expected a binary RPC response")
                        }
                        is Frame.Binary -> {
                            if (statusMarker.value != null) throw failure(Codes.INVALID_ARGUMENT, "RPC frame after status marker")
                            val bytes = frame.data
                            if (bytes.size > byteLimit) throw failure(Codes.RESOURCE_EXHAUSTED, "RPC frame exceeds byte limit")
                            // False only once the call has ended (closeInbound or the final cleanup).
                            if (!inbound.send(bytes)) return@launch
                        }
                        else -> {}
                    }
                }
                stop(closeOutcome())
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcResponseException) {
                stop(e)
                session.cancel()
            } catch (e: Throwable) {
                stop(failure(Codes.UNAVAILABLE, "WebSocket transport failed", sanitized(e, target)))
                session.cancel()
            }
        }

        val sending = Mutex()
        var outboundClosed = false
        suspend fun sendFrame(frame: Frame) {
            try {
                session.outgoing.send(frame)
            } catch (e: ClosedSendChannelException) {
                throw terminal.value ?: failure(Codes.UNAVAILABLE, "Socket closed")
            } catch (e: CancellationException) {
                // A socket cancelled by the pump (failure) or the peer fails `outgoing` with its cancellation cause; that is a
                // transport failure for this caller, not the caller's own cancellation.
                if (currentCoroutineContext().isActive) throw terminal.value ?: failure(Codes.UNAVAILABLE, "Socket closed", e)
                throw e
            }
        }
        val stream = object : RpcServerStream {
            override suspend fun receive(): ByteArray = inbound.receive()
            override suspend fun send(bytes: ByteArray) {
                sending.withLock {
                    check(!outboundClosed) { "Request stream is closed" }
                    if (bytes.size > byteLimit) throw failure(Codes.RESOURCE_EXHAUSTED, "RPC frame exceeds byte limit")
                    // Checked before anything is written so the stream stays usable (see desktopMaxOutboundWebSocketFrameBytes).
                    if (bytes.size > desktopMaxOutboundWebSocketFrameBytes) {
                        throw failure(Codes.RESOURCE_EXHAUSTED, "RPC frame exceeds the ${desktopMaxOutboundWebSocketFrameBytes / (1024 * 1024)} MiB outbound WebSocket limit of the Linux transport")
                    }
                    sendFrame(Frame.Binary(true, bytes))
                }
            }
            override suspend fun closeOutbound() {
                sending.withLock {
                    if (!outboundClosed) {
                        if (selectedProtocol != RPC_STREAM_PROTOCOL) throw failure(Codes.UNIMPLEMENTED, "Peer does not support request half-close")
                        sendFrame(Frame.Text(RPC_REQUESTS_END))
                        outboundClosed = true
                    }
                }
            }
            override suspend fun closeInbound() {
                stop(null)
                pump.cancel()
                session.cancel()
            }
        }
        try {
            readyCallback()
            stream.block()
        } finally {
            pump.cancel()
            inbound.close()
            session.cancel()
        }
    }
}

/**
 * Never carries Ktor's message verbatim: it can embed the handshake URL, which holds the ticket. Removes the ticketed URL
 * suffix, the ticket value as it appears in the URL, and its decoded and re-encoded forms (a message may quote only the
 * query value or a re-encoded URL).
 */
internal fun sanitized(error: Throwable, target: StreamTarget): Throwable {
    val suffix = target.url.removePrefix(target.safeUrl)
    val secrets = linkedSetOf<String>()
    if (suffix.isNotEmpty()) {
        secrets += suffix
        val encoded = suffix.substringAfterLast('=')
        val decoded = runCatching { encoded.decodeURLQueryComponent(plusIsSpace = true) }.getOrDefault(encoded)
        val raw = runCatching { encoded.decodeURLQueryComponent() }.getOrDefault(encoded)
        for (value in listOf(encoded, decoded, raw)) {
            secrets += value
            secrets += value.encodeURLParameter()
            secrets += value.encodeURLQueryComponent()
            secrets += value.encodeURLPath()
        }
    }
    var message = error.message.orEmpty()
    // Longest first so a full URL is not left half-redacted by one of its own parts.
    for (secret in secrets.filter { it.isNotEmpty() }.sortedByDescending { it.length }) message = message.replace(secret, "")
    message = message.replace(target.url, target.safeUrl)
    // Any mix of literal / percent-encoded (either hex case) / '+' spellings of the decoded ticket.
    if (suffix.isNotEmpty()) {
        val decoded = runCatching { suffix.substringAfterLast('=').decodeURLQueryComponent(plusIsSpace = true) }.getOrDefault("")
        if (decoded.isNotEmpty()) message = message.replace(anySpellingOf(decoded), "")
    }
    return RuntimeException("${error::class.simpleName}: $message")
}

private fun anySpellingOf(value: String): Regex {
    val pattern = StringBuilder("(?i)")
    for (ch in value) {
        val alternatives = mutableListOf(Regex.escape(ch.toString()))
        if (ch == ' ') alternatives += "\\+"
        val hex = ch.toString().encodeToByteArray().joinToString("") { "%" + (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        alternatives += hex
        pattern.append("(?:").append(alternatives.joinToString("|")).append(")")
    }
    return Regex(pattern.toString())
}

private fun handshakeFailure(error: Throwable, target: StreamTarget, url: String): RpcResponseException {
    if (error is RpcResponseException) return error
    return RpcResponseException(url, "WS", Codes.UNAVAILABLE, "WebSocket transport failed", sanitized(error, target))
}

/** Non-101 handshake answer: the HTTP status and grpc-status headers map exactly as on Apple and the JVM. */
private fun handshakeRejection(response: HttpResponse, url: String): RpcResponseException {
    val headers = response.headers.entries().associate { (name, values) -> name to values.joinToString(",") }
    val status = Status.fromHTTPCode(response.status.value, response.status.value.toString(), headers.rpcHeader(RPC_STATUS_HEADER))
    return RpcResponseException(url, "WS", status.code, status.message, null,
        RpcStatusDetails.decodeHeader(headers.rpcHeader(RPC_STATUS_DETAILS_HEADER), status.code))
}
