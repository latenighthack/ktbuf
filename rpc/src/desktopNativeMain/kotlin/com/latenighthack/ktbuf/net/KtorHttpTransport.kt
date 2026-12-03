package com.latenighthack.ktbuf.net

import com.latenighthack.ktbuf.proto.*
import com.latenighthack.ktbuf.rpc.MAX_RPC_MESSAGE_BYTES
import io.ktor.client.HttpClient as KtorClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.concurrent.AtomicReference

/** Thrown when a response exceeds the 16 MiB RPC limit; an [IllegalArgumentException] like the JVM transport's. */
internal class ResponseLimitException : IllegalArgumentException("RPC response exceeds 16 MiB limit")

/** The single place a desktop Ktor client is built, so engine configuration (TLS/CA, proxies) lives in [desktopEngine]. */
internal fun newDesktopKtorClient(): KtorClient = KtorClient(desktopEngine()) { install(WebSockets) }

/**
 * A lazily created Ktor client owned by one transport instance (used for streaming). [close] is idempotent. There is no
 * finalizer: an engine whose owner is never closed stays alive (a Curl engine closed from a GC cleaner thread races its
 * requests' completion handlers).
 */
internal class OwnedKtorClient {
    private val holder = lazy { newDesktopKtorClient() }
    val client: KtorClient get() = holder.value
    fun close() { if (holder.isInitialized()) closeSoon(holder.value) }
}

private const val CLOSE_GRACE_MILLIS = 250L
private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/**
 * Closes [client] off the calling coroutine. Closing the Curl engine while a just-cancelled request is still running its
 * completion handlers makes them schedule onto a closed dispatcher (an uncaught exception), so wait briefly for the
 * client's requests to finish. A transfer Curl never aborts (the stale one this close exists for) is closed after the grace period.
 */
private fun closeSoon(client: KtorClient) {
    closeScope.launch {
        // The caller that triggered this close may still be running cancellation handlers on another thread.
        delay(CLOSE_GRACE_MILLIS)
        withTimeoutOrNull(CLOSE_GRACE_MILLIS) { client.coroutineContext[Job]?.children?.toList()?.forEach { it.join() } }
        client.close()
    }
}

/**
 * The Ktor client used for unary calls. The Curl engine only notices coroutine cancellation when data moves, so a
 * cancelled or timed-out request to a silent server would stay connected. When a call is cancelled the client it ran
 * on is therefore retired: later calls get a fresh client, and the retired one is closed (aborting the stale transfer)
 * as soon as the calls still running on it finish. Calls that are not cancelled share one client and its connections.
 * A call that fails inside the engine (connection refused and the like) retires the client the same way.
 */
internal class UnaryKtorClient {
    private class Generation(val client: KtorClient) {
        class State(val inFlight: Int, val retired: Boolean)
        val state = AtomicReference(State(0, false))
        fun tryAcquire(): Boolean {
            while (true) {
                val s = state.value
                if (s.retired) return false
                if (state.compareAndSet(s, State(s.inFlight + 1, false))) return true
            }
        }
        /** Drops one in-flight call (when [release]) and/or retires; closes the client once retired and idle. */
        fun update(release: Boolean, retire: Boolean) {
            while (true) {
                val s = state.value
                val n = State(s.inFlight - if (release) 1 else 0, s.retired || retire)
                if (state.compareAndSet(s, n)) {
                    if (n.retired && n.inFlight == 0 && !(s.retired && s.inFlight == 0)) closeSoon(client)
                    return
                }
            }
        }
    }

    private val current = AtomicReference<Generation?>(null)

    private fun acquire(): Generation {
        while (true) {
            val existing = current.value
            if (existing != null) {
                if (existing.tryAcquire()) return existing
                current.compareAndSet(existing, null)
                continue
            }
            val created = Generation(newDesktopKtorClient())
            if (current.compareAndSet(null, created)) { created.tryAcquire(); return created }
            created.client.close()
        }
    }

    suspend fun <T> withClient(block: suspend (KtorClient) -> T): T {
        val generation = acquire()
        var cancelled = false
        try {
            return block(generation.client)
        } catch (e: CancellationException) {
            cancelled = true
            current.compareAndSet(generation, null)
            throw e
        } catch (e: RpcResponseException) {
            // A timed-out request is abandoned the same way as a cancelled one. An engine-level failure (such as a refused
            // connection) retires the engine too: Ktor's Curl engine can report that failure against the next, unrelated
            // request on the same engine, which would be wrong for a shared engine.
            if (e.code == Codes.CLIENT_TIMEOUT || e.isEngineFailure) { cancelled = true; current.compareAndSet(generation, null) }
            throw e
        } finally {
            generation.update(release = true, retire = cancelled)
        }
    }

    /** Retires the current client; it closes when its running calls end. */
    fun close() { current.getAndSet(null)?.update(release = false, retire = true) }
}

/** Maps a failed Ktor call to the RpcResponseException the other platforms produce; cancellation and limit errors pass through. */
internal fun Throwable.toRpcTransportFailure(url: String, verb: String): Throwable = when (this) {
    is CancellationException, is RpcResponseException, is ResponseLimitException -> this
    is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException ->
        RpcResponseException(url, verb, Codes.CLIENT_TIMEOUT, message ?: "Request timed out", this)
    else -> RpcResponseException(url, verb, Codes.UNAVAILABLE, message ?: this::class.simpleName ?: "Transport failure", this)
}

/** True for an UNAVAILABLE produced by [toRpcTransportFailure] (the cause is the engine's own exception), not from an HTTP status. */
private val RpcResponseException.isEngineFailure: Boolean
    get() = code == Codes.UNAVAILABLE && cause.let { it != null && it::class != RuntimeException::class }

/** XHR-style response headers as on JS: lowercase names, repeated values joined with ", ". */
internal fun io.ktor.http.Headers.toRpcHeaderMap(): Map<String, String> {
    val result = linkedMapOf<String, String>()
    entries().forEach { (name, values) ->
        val key = name.lowercase()
        val joined = values.joinToString(", ")
        result[key] = result[key]?.let { "$it, $joined" } ?: joined
    }
    return result
}

private suspend fun io.ktor.client.statement.HttpResponse.boundedBody(): ByteArray {
    val declared = headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > MAX_RPC_MESSAGE_BYTES) throw ResponseLimitException()
    val channel = bodyAsChannel()
    val bytes = channel.readBuffer(MAX_RPC_MESSAGE_BYTES.toLong() + 1).readByteArray()
    // A bounded read stops quietly at a failed channel; a body cut short by a transport error must not look complete.
    channel.closedCause?.let { throw it }
    if (bytes.size > MAX_RPC_MESSAGE_BYTES) throw ResponseLimitException()
    return bytes
}

/**
 * Maps a complete HTTP answer to an [RpcResponse], or to the RpcResponseException the other platforms produce for a non-2xx
 * status or a contradictory grpc-status header (the Apple/JVM status and details mapping). [headers] has lowercase names.
 */
internal fun rpcResponseFor(url: String, verb: String, code: Int, headers: Map<String, String>, result: ByteArray): RpcResponse {
    val statusHeader = headers.rpcHeader(RPC_STATUS_HEADER)
    if (code !in 200..299 || (statusHeader != null && Status.fromHTTPCode(code, null, statusHeader).code != Codes.OK)) {
        val message = result.decodeToString()
        val status = Status.fromHTTPCode(code, message, statusHeader)
        throw RpcResponseException(url, verb, status.code, status.message, RuntimeException(message),
            RpcStatusDetails.decodeHeader(headers.rpcHeader(RPC_STATUS_DETAILS_HEADER), status.code))
    }
    return RpcResponse(result, headers)
}

/**
 * One HTTP request on [this] client. [timeoutMillis] bounds the whole call (CLIENT_TIMEOUT on expiry, as Apple's
 * NSURLErrorTimedOut mapping). Non-2xx responses and contradictory grpc-status headers become RpcResponseException with
 * the Apple/JVM status and details mapping; transport failures become UNAVAILABLE.
 */
internal suspend fun KtorClient.performRequest(
    url: String, method: String, bytes: ByteArray, headers: Map<String, String>, timeoutMillis: Long? = null
): RpcResponse {
    val verb = method.uppercase()
    val contentType = headers.entries.firstOrNull { it.key.equals(HttpHeaders.ContentType, ignoreCase = true) }?.value
    suspend fun run(): RpcResponse = try {
        prepareRequest(url) {
            this.method = HttpMethod.parse(verb)
            headers.forEach { (name, value) -> if (!name.equals(HttpHeaders.ContentType, ignoreCase = true)) header(name, value) }
            if (verb != "GET" && verb != "HEAD") setBody(ByteArrayContent(bytes, contentType?.let { ContentType.parse(it) }))
        }.execute { response ->
            val result = response.boundedBody()
            rpcResponseFor(url, verb, response.status.value, response.headers.toRpcHeaderMap(), result)
        }
    } catch (e: Throwable) { throw e.toRpcTransportFailure(url, verb) }
    return withCallTimeout(url, verb, timeoutMillis) { run() }
}

/** Bounds a whole call by [timeoutMillis] (when set), failing with CLIENT_TIMEOUT as Apple's NSURLErrorTimedOut mapping does. */
internal suspend fun withCallTimeout(url: String, verb: String, timeoutMillis: Long?, block: suspend () -> RpcResponse): RpcResponse {
    if (timeoutMillis == null) return block()
    return withTimeoutOrNull(timeoutMillis) { block() }
        ?: throw RpcResponseException(url, verb, Codes.CLIENT_TIMEOUT, "Call timed out after $timeoutMillis ms")
}

/**
 * The engine behind unary calls: Ktor's Curl engine on Linux ([KtorUnaryTransport]), WinHTTP directly on Windows (Ktor's
 * WinHttp engine cannot abort a request that is waiting for its response). [call] bounds the whole call by [timeoutMillis]
 * (CLIENT_TIMEOUT on expiry) and maps failures to the RpcResponseException the other platforms produce.
 */
internal interface UnaryTransport {
    suspend fun call(url: String, method: String, bytes: ByteArray, headers: Map<String, String>, timeoutMillis: Long? = null): RpcResponse
    /** Releases what the transport owns once its running calls have ended; further calls are not made. */
    fun close()
}

internal expect fun newUnaryTransport(): UnaryTransport

/** Unary calls over Ktor clients that are recycled after a cancelled or timed-out call (see [UnaryKtorClient]). */
internal class KtorUnaryTransport : UnaryTransport {
    private val clients = UnaryKtorClient()
    override suspend fun call(url: String, method: String, bytes: ByteArray, headers: Map<String, String>, timeoutMillis: Long?): RpcResponse =
        clients.withClient { it.performRequest(url, method, bytes, headers, timeoutMillis) }
    override fun close() = clients.close()
}
