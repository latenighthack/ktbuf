package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import org.w3c.dom.WebSocket

val isNode: Boolean = js("typeof process !== 'undefined' && process.versions != null && process.versions.node != null") as Boolean

actual class HttpRpcClient actual constructor(private val serverPath: String, private val useApiGateway: Boolean) : RpcClient {
    private var callTimeoutMillis: Long? = null
    actual constructor(serverPath: String, useApiGateway: Boolean, callTimeoutMillis: Long) : this(serverPath, useApiGateway) {
        require(callTimeoutMillis > 0) { "Call timeout must be positive" }
        this.callTimeoutMillis = callTimeoutMillis
    }
    private var streamTicketProvider: StreamTicketProvider? = null
    private var streamTicketParameter: String = DEFAULT_STREAM_TICKET_PARAMETER
    actual constructor(serverPath: String, useApiGateway: Boolean, streamTicketProvider: StreamTicketProvider?, streamTicketParameter: String) : this(serverPath, useApiGateway) {
        require(streamTicketParameter.isNotBlank()) { "Stream ticket parameter must not be blank" }
        this.streamTicketProvider = streamTicketProvider
        this.streamTicketParameter = streamTicketParameter
    }
    private val lifecycle = com.latenighthack.ktbuf.net.RpcClientLifecycle()
    actual fun close() = lifecycle.close()
    actual suspend fun closeAndJoin() = lifecycle.closeAndJoin()

    actual override suspend fun unaryCall(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        request: ByteArray
    ): RpcResponse = lifecycle.call {
        val base = rpcHttpBaseUrl(serverPath)
        val path = if (useApiGateway) method.toApiGatewayPath(base) else method.toPath(base)
        val perform: suspend () -> RpcResponse = {
            performJsHttpRequest(path, "POST", request, mapOf("Content-Type" to "application/proto") + headers)
        }
        // Fetch has no deadline of its own; an elapsed deadline is a status, not cancellation.
        val timeout = callTimeoutMillis ?: return@call perform()
        withTimeoutOrNull(timeout) { perform() }
            ?: throw RpcResponseException(method.toPath(""), "POST", Codes.DEADLINE_EXCEEDED, "Call exceeded ${timeout} ms")
    }

    private class WebSocketServerStream(private val socket: WebSocket, private val errorUrl: String) : RpcServerStream {
        private val inbound = Channel<ByteArray>(64)
        private val ready = CompletableDeferred<Unit>()
        private val byteLimit = com.latenighthack.ktbuf.ProtobufLimits().maxMessageBytes
        private var queuedBytes = 0
        private var outboundClosed = false
        private var failure: Throwable? = null
        private var statusMarker: String? = null
        private fun error(code: Codes, message: String) = RpcResponseException(errorUrl, "WS", code, message)
        private fun fail(cause: Throwable) {
            if (failure == null) failure = cause
            ready.completeExceptionally(cause)
            inbound.close(cause)
            socket.close()
        }
        init {
            socket.asDynamic().binaryType = "arraybuffer"
            socket.onopen = { ready.complete(Unit); Unit }
            socket.onclose = { event ->
                val closed = event.asDynamic()
                val status = Status.fromWSCode(closed.code as? Int ?: 1006, closed.reason as? String)
                val cause = if (status.code == Codes.OK) null else RpcResponseException(errorUrl, "WS", status.code, status.message, null, RpcStatusDetails.decodeMarker(statusMarker, status.code))
                if (cause != null && failure == null) failure = cause
                if (!ready.isCompleted) ready.completeExceptionally(cause ?: error(Codes.UNAVAILABLE, "Socket closed before opening"))
                inbound.close(cause)
                Unit
            }
            if (isNode) {
                // Node's ws exposes the rejected upgrade response; browsers expose nothing, so they stay UNAVAILABLE.
                socket.asDynamic().on("unexpected-response") { request: dynamic, response: dynamic ->
                    val code = (response.statusCode as Int)
                    val headers = HashMap<String, String>()
                    for (name in js("Object.keys(response.headers)").unsafeCast<Array<String>>()) headers[name] = response.headers[name].toString()
                    val status = if (code >= 400) Status.fromHTTPCode(code, response.statusMessage as? String, headers.rpcHeader(RPC_STATUS_HEADER)) else null
                    fail(RpcResponseException(errorUrl, "WS", status?.code ?: Codes.UNAVAILABLE, status?.message ?: "Unexpected server response: $code", null,
                        status?.let { RpcStatusDetails.decodeHeader(headers.rpcHeader(RPC_STATUS_DETAILS_HEADER), it.code) }))
                    response.resume()
                    request.destroy()
                }
            }
            socket.onerror = { event ->
                fail(error(Codes.UNAVAILABLE, event.asDynamic().message as? String ?: "WebSocket transport failed"))
            }
            socket.onmessage = { event ->
                val data = event.data
                if (js("typeof data === 'string'") as Boolean && statusMarker == null && RpcStatusDetails.isMarker(data as String)) {
                    // One status marker may precede the error close; any other text is a protocol error.
                    statusMarker = data as String
                } else if (statusMarker != null) fail(error(Codes.INVALID_ARGUMENT, "RPC frame after status marker"))
                else if (!(js("data instanceof ArrayBuffer") as Boolean)) fail(error(Codes.INVALID_ARGUMENT, "Expected a binary RPC response"))
                else {
                    val bytes = Int8Array(data as ArrayBuffer).unsafeCast<ByteArray>()
                    if (bytes.size > byteLimit - queuedBytes) fail(error(Codes.RESOURCE_EXHAUSTED, "RPC response queue exceeds byte limit"))
                    else {
                        queuedBytes += bytes.size
                        if (!inbound.trySend(bytes).isSuccess) {
                            queuedBytes -= bytes.size
                            if (!inbound.isClosedForSend) fail(error(Codes.RESOURCE_EXHAUSTED, "RPC response queue is full"))
                        }
                    }
                }
            }
        }
        suspend fun awaitOpen() { ready.await() }
        override suspend fun receive(): ByteArray = inbound.receive().also { queuedBytes -= it.size }
        private fun checkWritable() {
            failure?.let { throw it }
            if (socket.readyState.toInt() != 1) throw error(Codes.UNAVAILABLE, "WebSocket is not open")
            check(!outboundClosed) { "Request stream is closed" }
        }
        override suspend fun send(bytes: ByteArray) {
            ready.await(); checkWritable()
            val pendingBytes = socket.bufferedAmount.toDouble()
            if (bytes.size > byteLimit || pendingBytes + bytes.size > byteLimit) throw error(Codes.RESOURCE_EXHAUSTED, "RPC outgoing queue exceeds byte limit")
            socket.send(bytes.unsafeCast<Int8Array>())
        }
        override suspend fun closeOutbound() {
            ready.await()
            if (outboundClosed) return
            checkWritable()
            if (socket.protocol != RPC_STREAM_PROTOCOL) throw error(Codes.UNIMPLEMENTED, "Peer does not support request half-close")
            socket.send(RPC_REQUESTS_END)
            outboundClosed = true
        }
        override suspend fun closeInbound() { inbound.cancel(); socket.close() }
        fun dispose() {
            // onclose remains installed to observe termination; it never touches browser-only globals.
            socket.onmessage = null
            inbound.cancel()
            socket.close()
        }
    }

    actual override suspend fun serverStreamingCall(method: RpcMethodSpecifier, block: suspend RpcServerStream.() -> Unit, readyCallback: () -> Unit) =
        serverStreamingCall(method, emptyMap(), block, readyCallback)

    actual override suspend fun serverStreamingCall(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        block: suspend RpcServerStream.() -> Unit,
        readyCallback: () -> Unit
    ) = lifecycle.call {
        coroutineScope {
            require(headers.keys.none { it.equals("Sec-WebSocket-Protocol", true) }) { "RPC protocol header is reserved" }
            val base = rpcWebSocketBaseUrl(serverPath)
            val safeUrl = if (useApiGateway) method.toApiGatewayPath(base) else method.toPath(base)
            // Reject before asking for a ticket so a call that cannot be sent never consumes one.
            if (!isNode && headers.isNotEmpty()) throw RpcResponseException(safeUrl, "WS", Codes.UNIMPLEMENTED, "Browser WebSocket does not support custom handshake headers")
            // Only the handshake carries the ticket; every error uses the ticket-free URL.
            val target = resolveStreamTarget(method, safeUrl, streamTicketProvider, streamTicketParameter)
            val url = target.url
            val protocols = arrayOf(RPC_STREAM_PROTOCOL, RPC_STATUS_DETAILS_PROTOCOL)
            val socket = if (isNode) {
                val socketConstructor = js("require('ws')")
                val headerObject = js("({})")
                headers.forEach { (name, value) -> headerObject[name] = value }
                val configuration = js("({ maxPayload: 16777216, perMessageDeflate: false })")
                configuration.headers = headerObject
                js("new socketConstructor(url, protocols, configuration)").unsafeCast<WebSocket>()
            } else {
                WebSocket(url, protocols)
            }
            val stream = WebSocketServerStream(socket, safeUrl)
            try {
                stream.awaitOpen()
                readyCallback()
                stream.block()
            } finally { stream.dispose() }
        }
    }
}
