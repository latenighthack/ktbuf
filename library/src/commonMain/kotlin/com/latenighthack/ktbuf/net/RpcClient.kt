package com.latenighthack.ktbuf.net

import com.latenighthack.ktbuf.ProtobufReader
import com.latenighthack.ktbuf.ProtobufWriter
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.wkt.ErrorInfo
import com.latenighthack.ktbuf.wkt.RpcStatus
import kotlinx.coroutines.flow.Flow

private fun String.urlComponent(): String = buildString {
    for (byte in this@urlComponent.encodeToByteArray()) {
        val value = byte.toInt() and 255
        if (value in 65..90 || value in 97..122 || value in 48..57 || value == 45 || value == 46 || value == 95 || value == 126) append(value.toChar())
        else { append('%'); append("0123456789ABCDEF"[value ushr 4]); append("0123456789ABCDEF"[value and 15]) }
    }
}

private fun RpcMethodSpecifier.queryString(): String = if (additionalParameters.isEmpty()) "" else
    additionalParameters.entries.joinToString("&", prefix = "?") { "${it.key.urlComponent()}=${it.value.urlComponent()}" }

fun RpcMethodSpecifier.toPath(serverPath: String) = "${serverPath.trimEnd('/')}/api/${"$packageName.$serviceName".urlComponent()}/${methodName.urlComponent()}${queryString()}"
fun RpcMethodSpecifier.toApiGatewayPath(serverPath: String) = "${serverPath.trimEnd('/')}/ws_${packageName.replace('.', '_').urlComponent()}_${serviceName.replace('.', '_').urlComponent()}_${methodName.urlComponent()}${queryString()}"

/** Bare addresses use HTTP; explicit HTTP/WS schemes retain their security choice. */
fun rpcHttpBaseUrl(serverPath: String): String {
    require(serverPath.isNotBlank() && serverPath.none { it.isWhitespace() || it == '?' || it == '#' }) { "Invalid RPC base URL" }
    val scheme = serverPath.substringBefore("://", "").lowercase()
    val base = when (scheme) {
        "" -> "http://$serverPath"
        "http", "https" -> "$scheme://${serverPath.substringAfter("://")}"
        "ws" -> "http://${serverPath.substringAfter("://")}"
        "wss" -> "https://${serverPath.substringAfter("://")}"
        else -> throw IllegalArgumentException("Unsupported RPC URL scheme: $scheme")
    }
    require(base.substringAfter("://").substringBefore('/').isNotEmpty()) { "RPC base URL requires a host" }
    return base.trimEnd('/')
}

fun rpcWebSocketBaseUrl(serverPath: String): String = rpcHttpBaseUrl(serverPath).let {
    if (it.startsWith("https://")) "wss://${it.removePrefix("https://")}" else "ws://${it.removePrefix("http://") }"
}

data class GrpcRequestContext(
    val originalUrl: String,
    val headers: Map<String, String>,
    val query: Map<String, String>,
    val extensions: Map<String, Any>,
    val serverDescriptor: ServerDescriptor,
    val methodDescriptor: ServerMethodDescriptor<*, *, *>
)

sealed class StreamControlEvent<T : Any> {
    class Close<T : Any> : StreamControlEvent<T>()
    data class Message<T : Any>(val message: T) : StreamControlEvent<T>()
}

sealed class ServerMethod<Req : Any, Res : Any, Srv: Any> {
    data class Unary<Req : Any, Res : Any, Srv: Any>(val handler: suspend Srv.(GrpcRequestContext, Req) -> Res) : ServerMethod<Req, Res, Srv>()
    data class ClientStreaming<Req : Any, Res : Any, Srv: Any>(val handler: suspend Srv.(GrpcRequestContext, Flow<Req>) -> Res) : ServerMethod<Req, Res, Srv>()
    data class ServerStreaming<Req : Any, Res : Any, Srv: Any>(val handler: suspend Srv.(GrpcRequestContext, Req) -> Flow<StreamControlEvent<Res>>) : ServerMethod<Req, Res, Srv>()
    data class ClientServerStreaming<Req : Any, Res : Any, Srv: Any>(val handler: suspend Srv.(GrpcRequestContext, Flow<Req>) -> Flow<StreamControlEvent<Res>>) : ServerMethod<Req, Res, Srv>()
}

data class ServerMethodDescriptor<Req : Any, Res : Any, Srv: Any>(
    val methodName: String,
    val requestParser: (ProtobufReader) -> Req,
    val responseSerializer: (ProtobufWriter, Any) -> Unit,
    val streamingIn: Boolean,
    val streamingOut: Boolean,
    val handler: ServerMethod<Req, Res, Srv>,
    val dummy: Int = 0
) {
    constructor(
        methodName: String,
        requestParser: (ProtobufReader) -> Req,
        typedResponseSerializer: Res.(ProtobufWriter) -> Unit,
        streamingIn: Boolean,
        streamingOut: Boolean,
        handler: ServerMethod<Req, Res, Srv>
    ) : this(methodName, requestParser, { writer, type ->
        @Suppress("UNCHECKED_CAST")
        (type as Res).typedResponseSerializer(writer)
    }, streamingIn, streamingOut, handler)
}

data class ServerDescriptor(
    val packageName: String,
    val serviceName: String,
    val methods: List<ServerMethodDescriptor<*, *, *>>
)

interface RpcInterceptor {
}

typealias UnaryRpcCallback = suspend (RpcMethodSpecifier, Map<String, String>, ByteArray) -> RpcResponse
typealias StreamingRpcOpenCallback = suspend (method: RpcMethodSpecifier) -> Unit
typealias StreamingRpcSendCallback = suspend (method: RpcMethodSpecifier, request: ByteArray) -> Unit
typealias StreamingRpcReceiveCallback = suspend (method: RpcMethodSpecifier) -> ByteArray

interface UnaryRpcInterceptor: RpcInterceptor {

    suspend fun intercept(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        requestData: ByteArray,
        next: UnaryRpcCallback
    ): RpcResponse
}

interface StreamingRpcInterceptor: RpcInterceptor {
    suspend fun interceptOpen(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        next: suspend (method: RpcMethodSpecifier, headers: Map<String, String>) -> Unit
    )

    suspend fun interceptSend(
        method: RpcMethodSpecifier,
        request: ByteArray,
        next: suspend (method: RpcMethodSpecifier, request: ByteArray) -> Unit
    )

    suspend fun interceptReceive(
        method: RpcMethodSpecifier,
        next: suspend (method: RpcMethodSpecifier) -> ByteArray
    ): ByteArray
}

private class InterceptedServerStream(
    private val method: RpcMethodSpecifier,
    private val interceptor: StreamingRpcInterceptor,
    private val next: RpcServerStream
): RpcServerStream {
    override suspend fun receive(): ByteArray {
        return interceptor.interceptReceive(method) {
            next.receive()
        }
    }

    override suspend fun send(bytes: ByteArray) {
        return interceptor.interceptSend(method, bytes) { _, transformed ->
            next.send(transformed)
        }
    }

    override suspend fun closeOutbound() {
        next.closeOutbound()
    }

    override suspend fun closeInbound() {
        next.closeInbound()
    }
}

class InterceptingRpcClient(
    private val rpcClient: RpcClient,
    private val interceptors: List<RpcInterceptor>
): RpcClient {
    override suspend fun unaryCall(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        request: ByteArray
    ): RpcResponse {
        val wrappedCall = interceptors.fold(rpcClient::unaryCall as UnaryRpcCallback) { nextCall, interceptor ->
            if (interceptor !is UnaryRpcInterceptor) {
                nextCall
            } else {
                return@fold { method, headers, request ->
                    interceptor.intercept(method, headers, request, nextCall)
                }
            }
        }

        return wrappedCall(method, headers, request)
    }

    override suspend fun serverStreamingCall(method: RpcMethodSpecifier, block: suspend RpcServerStream.() -> Unit, readyCallback: () -> Unit) =
        serverStreamingCall(method, emptyMap(), block, readyCallback)

    override suspend fun serverStreamingCall(method: RpcMethodSpecifier, headers: Map<String, String>, block: suspend RpcServerStream.() -> Unit, readyCallback: () -> Unit) {
        val open: suspend (RpcMethodSpecifier, Map<String, String>) -> Unit = { actualMethod, actualHeaders ->
            rpcClient.serverStreamingCall(actualMethod, actualHeaders, {
                val stream = interceptors.fold(this) { next, interceptor ->
                    if (interceptor is StreamingRpcInterceptor) InterceptedServerStream(actualMethod, interceptor, next) else next
                }
                stream.block()
            }, readyCallback)
        }
        val intercepted = interceptors.fold(open) { next, interceptor ->
            if (interceptor is StreamingRpcInterceptor) {
                { actualMethod, actualHeaders -> interceptor.interceptOpen(actualMethod, actualHeaders, next) }
            } else next
        }
        intercepted(method, headers)
    }

}

/**
 * An RPC failure. [status] carries the peer's google.rpc.Status (details such as ErrorInfo) when it sent one that
 * decoded and matched [code]; otherwise it is null and only the code and message are available. On the server,
 * throw it with a [status] to send details to the client.
 */
class RpcResponseException(
    val path: String,
    val verb: String,
    val code: Codes,
    val errorMessage: String,
    cause: Throwable? = null,
    val status: RpcStatus? = null
) : Exception("$verb - $code: $path (${errorMessage.trim()})", cause) {
    /** Source- and binary-compatible with the constructor that predates [status]. */
    constructor(path: String, verb: String, code: Codes, errorMessage: String, cause: Throwable? = null) :
        this(path, verb, code, errorMessage, cause, null)

    /** The first google.rpc.ErrorInfo in [status]; null when absent or malformed. */
    val errorInfo: ErrorInfo?
        get() = status?.details?.firstNotNullOfOrNull { runCatching { it.unpackErrorInfo() }.getOrNull() }

    fun retriable(): Boolean = code.retriable()
}

/** Default query parameter that carries a [StreamTicketProvider] ticket on WebSocket handshakes. */
const val DEFAULT_STREAM_TICKET_PARAMETER = "ktbuf-ticket"

/**
 * Supplies a single-use connection ticket for one WebSocket handshake. It is called exactly once per
 * streaming call, just before the handshake URL is built, never for unary calls, and its result is never
 * cached or reused (a retry or reconnect asks again). Return null to send no ticket. The ticket travels in
 * the handshake URL, so it must be single-use with a short lifetime; never return a reusable credential.
 * An exception thrown by the provider fails the call unchanged (cancellation stays cancellation).
 */
fun interface StreamTicketProvider {
    suspend fun ticket(method: RpcMethodSpecifier): String?
}

/** Appends `parameter=ticket` (URL-encoded) to [url], using `?` or `&` as appropriate. */
fun appendStreamTicket(url: String, parameter: String, ticket: String): String =
    "$url${if ('?' in url) '&' else '?'}${parameter.urlComponent()}=${ticket.urlComponent()}"

data class RpcMethodSpecifier(
    val packageName: String,
    val serviceName: String,
    val methodName: String,
    val additionalParameters: Map<String, String> = emptyMap()
)

class RpcResponse(val data: ByteArray, val headers: Map<String, String>)

/** Negotiated WebSocket protocol: binary protobuf requests, then one text half-close marker. */
const val RPC_STREAM_PROTOCOL = "ktbuf.stream.v1"
const val RPC_REQUESTS_END = "ktbuf.requests.end"

interface RpcServerStream {
    @Throws(IllegalStateException::class, RpcResponseException::class)
    suspend fun receive(): ByteArray

    @Throws(IllegalStateException::class)
    suspend fun send(bytes: ByteArray)

    /** Completes requests while retaining responses until the peer sends successful EOF.
     * A peer that did not negotiate half-close must fail explicitly rather than discard replies. */
    suspend fun closeOutbound()

    suspend fun closeInbound()
}

public interface RpcClient {
    suspend fun unaryCall(method: RpcMethodSpecifier, headers: Map<String, String>, request: ByteArray): RpcResponse

    suspend fun serverStreamingCall(
        method: RpcMethodSpecifier,
        block: suspend RpcServerStream.() -> Unit,
        readyCallback: () -> Unit
    )
    /** Compatible default for transports that implement the original streaming API. */
    suspend fun serverStreamingCall(method: RpcMethodSpecifier, headers: Map<String, String>, block: suspend RpcServerStream.() -> Unit, readyCallback: () -> Unit) {
        if (headers.isNotEmpty()) throw RpcResponseException(method.toPath(""), "WS", Codes.UNIMPLEMENTED, "Transport does not support streaming headers")
        serverStreamingCall(method, block, readyCallback)
    }

}
