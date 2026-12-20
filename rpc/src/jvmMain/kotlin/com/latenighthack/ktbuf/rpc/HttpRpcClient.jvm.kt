package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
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

    private val client: OkHttpClient = defaultOkHttpClient
    // Derived clients share the default connection pool and dispatcher; only unary timing differs.
    private val unaryClient: OkHttpClient by lazy {
        callTimeoutMillis?.let { timeout ->
            client.newBuilder()
                .readTimeout(timeout, java.util.concurrent.TimeUnit.MILLISECONDS)
                .writeTimeout(timeout, java.util.concurrent.TimeUnit.MILLISECONDS)
                .callTimeout(timeout, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
        } ?: client
    }

    actual override suspend fun unaryCall(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        request: ByteArray
    ): RpcResponse = lifecycle.call {
        checkedRpcMessage(request)
        suspendCancellableCoroutine { continuation ->
            val path = if (useApiGateway) {
                method.toApiGatewayPath(rpcHttpBaseUrl(serverPath))
            } else {
                method.toPath(rpcHttpBaseUrl(serverPath))
            }
            val unaryRequest = Request.Builder()
                .url(path)
                .headers(Headers.headersOf(
                    *headers
                        .entries
                        .fold(mutableListOf<String>()) { list, entry ->
                            list.add(entry.key)
                            list.add(entry.value)

                            list
                        }
                        .toTypedArray()
                ))
                .post(request.toRequestBody("application/proto".toMediaType()))
                .build()
            val call = unaryClient.newCall(unaryRequest)

            call.enqueue(object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val statusHeader = response.headers.values(RPC_STATUS_HEADER).takeIf { it.isNotEmpty() }?.joinToString(",")
                            if (response.code > 299 || response.code < 200 ||
                                (statusHeader != null && Status.fromHTTPCode(response.code, null, statusHeader).code != Codes.OK)) {
                                val errorMessage = response.body!!.boundedBytes().decodeToString()
                                val status = Status.fromHTTPCode(response.code, errorMessage, statusHeader)
                                throw RpcResponseException(method.toPath(""), "POST", status.code, status.message, RuntimeException(errorMessage),
                                    RpcStatusDetails.decodeHeader(response.headers.values(RPC_STATUS_DETAILS_HEADER).takeIf { it.isNotEmpty() }?.joinToString(","), status.code))
                            } else {
                                RpcResponse(response.body!!.boundedBytes(), response.headers.toMap())
                            }
                        }
                    }
                    continuation.completeCallback(result)
                }

                override fun onFailure(call: Call, e: IOException) {
                    continuation.completeCallback(Result.failure(e))
                }
            })

            continuation.invokeOnCancellation {
                call.cancel()
            }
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
            val byteLimit = com.latenighthack.ktbuf.ProtobufLimits().maxMessageBytes.toLong()
            // Bounded by frames and bytes; onMessage waits for room instead of failing the call (see onMessage).
            val inbound = RpcInboundBuffer(byteLimit)
            val ready = CompletableDeferred<Unit>()
            val transportFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            var outboundClosed = false
            var halfCloseSupported = false
            val sending = kotlinx.coroutines.sync.Mutex()
            var socket: WebSocket? = null
            var statusMarker: String? = null
            val wsUrl = rpcWebSocketBaseUrl(serverPath)
            val safeUrl = if (useApiGateway) method.toApiGatewayPath(wsUrl) else method.toPath(wsUrl)
            // Only the handshake request carries the ticket; every error uses the ticket-free URL.
            val target = resolveStreamTarget(method, safeUrl, streamTicketProvider, streamTicketParameter)
            val url = target.safeUrl
            fun error(code: Codes, message: String, cause: Throwable? = null) = RpcResponseException(url, "WS", code, message, cause)
            fun fail(webSocket: WebSocket, cause: Throwable) {
                transportFailure.compareAndSet(null, cause)
                ready.completeExceptionally(cause)
                inbound.close(cause)
                webSocket.cancel()
            }
            fun finish(code: Int, reason: String) {
                val status = Status.fromWSCode(code, reason)
                val cause = if (status.code == Codes.OK) null else RpcResponseException(url, "WS", status.code, status.message, null, RpcStatusDetails.decodeMarker(statusMarker, status.code))
                if (cause != null) transportFailure.compareAndSet(null, cause)
                if (!ready.isCompleted) ready.completeExceptionally(cause ?: error(Codes.UNAVAILABLE, "Socket closed before opening"))
                inbound.close(cause)
            }
            /**
             * OkHttp closes the socket when its outgoing queue would exceed 16 MiB, and has no drain callback. Wait (polling)
             * until the queue is below [OUTBOUND_QUEUE_HIGH_WATER_BYTES] or empty, so a burst of requests to a server that
             * is applying backpressure waits instead of killing the stream. An empty queue always admits one frame of up
             * to the 16 MiB message limit.
             */
            suspend fun awaitOutboundRoom(webSocket: WebSocket, size: Long) {
                var pause = 1L
                while (true) {
                    val queued = webSocket.queueSize()
                    if (queued == 0L || queued + size <= OUTBOUND_QUEUE_HIGH_WATER_BYTES) return
                    transportFailure.get()?.let { throw it }
                    if (inbound.isClosed) return  // The call has ended; OkHttp rejects the send below.
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(10L)
                }
            }
            val stream = object : RpcServerStream {
                override suspend fun receive(): ByteArray = inbound.receive()
                override suspend fun send(bytes: ByteArray) {
                    ready.await()
                    sending.lock()
                    try {
                        check(!outboundClosed) { "Request stream is closed" }
                        if (bytes.size > byteLimit) throw error(Codes.RESOURCE_EXHAUSTED, "RPC frame exceeds byte limit")
                        awaitOutboundRoom(checkNotNull(socket), bytes.size.toLong())
                        if (!checkNotNull(socket).send(bytes.toByteString())) throw transportFailure.get() ?: error(Codes.UNAVAILABLE, "WebSocket rejected the outgoing message")
                    } finally { sending.unlock() }
                }
                override suspend fun closeOutbound() {
                    sending.lock()
                    try {
                        if (!outboundClosed) {
                            ready.await()
                            if (!halfCloseSupported) throw error(Codes.UNIMPLEMENTED, "Peer does not support request half-close")
                            awaitOutboundRoom(checkNotNull(socket), RPC_REQUESTS_END.length.toLong())
                            if (!checkNotNull(socket).send(RPC_REQUESTS_END)) throw transportFailure.get() ?: error(Codes.UNAVAILABLE, "WebSocket rejected request half-close")
                            outboundClosed = true
                        }
                    } finally { sending.unlock() }
                }
                override suspend fun closeInbound() { inbound.close() }
            }
            try {
                socket = client.newWebSocket(Request.Builder().url(target.url).apply { headers.forEach { (name, value) ->
                    require(!name.equals("Sec-WebSocket-Protocol", true)) { "RPC protocol header is reserved" }
                    header(name, value)
                    }
    }.header("Sec-WebSocket-Protocol", "$RPC_STREAM_PROTOCOL, $RPC_STATUS_DETAILS_PROTOCOL").build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        halfCloseSupported = response.header("Sec-WebSocket-Protocol") == RPC_STREAM_PROTOCOL
                        ready.complete(Unit)
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        finish(code, reason)
                        webSocket.close(1000, null)
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { finish(code, reason) }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val status = response?.takeIf { it.code >= 400 }?.let { Status.fromHTTPCode(it.code, it.message, it.header(RPC_STATUS_HEADER)) }
                        fail(webSocket, RpcResponseException(url, "WS", status?.code ?: Codes.UNAVAILABLE, status?.message ?: "WebSocket transport failed", t,
                            status?.let { RpcStatusDetails.decodeHeader(response.header(RPC_STATUS_DETAILS_HEADER), it.code) }))
                        response?.body?.close()
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (inbound.isClosed) return
                        if (statusMarker != null) { fail(webSocket, error(Codes.INVALID_ARGUMENT, "Binary RPC frame after status marker")); return }
                        if (bytes.size > byteLimit) { fail(webSocket, error(Codes.RESOURCE_EXHAUSTED, "RPC frame exceeds byte limit")); return }
                        // Flow control. This runs on the socket's own reader thread, so waiting here for the caller to
                        // make room stops OkHttp reading the socket and TCP pushes back on the server. The wait ends as
                        // soon as the call ends: fail, finish, closeInbound and the final cancel all close `inbound`.
                        runBlocking { inbound.send(bytes.toByteArray()) }
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        // One status marker may precede the error close; any other text is a protocol error.
                        if (statusMarker == null && RpcStatusDetails.isMarker(text)) statusMarker = text
                        else fail(webSocket, error(Codes.INVALID_ARGUMENT, "Expected a binary RPC response"))
                    }
                })
                ready.await()
                readyCallback()
                stream.block()
            } finally {
                inbound.cancel()
                socket?.cancel()
            }
        }
    }
}

private fun ResponseBody.boundedBytes(): ByteArray {
    require(contentLength() <= MAX_RPC_MESSAGE_BYTES) { "RPC response exceeds 16 MiB limit" }
    val output = java.io.ByteArrayOutputStream()
    byteStream().use { input ->
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            require(read <= MAX_RPC_MESSAGE_BYTES - output.size()) { "RPC response exceeds 16 MiB limit" }
            output.write(buffer, 0, read)
        }
    }
    return output.toByteArray()
}

/** Outgoing bytes OkHttp may hold before a stream send waits (OkHttp itself closes the socket past 16 MiB). */
private const val OUTBOUND_QUEUE_HIGH_WATER_BYTES = 1L * 1024 * 1024
