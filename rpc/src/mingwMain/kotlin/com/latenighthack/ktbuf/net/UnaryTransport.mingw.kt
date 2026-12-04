@file:OptIn(ExperimentalForeignApi::class)

package com.latenighthack.ktbuf.net

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.fullPath
import io.ktor.http.isSecure
import io.ktor.http.takeFrom
import com.latenighthack.ktbuf.rpc.MAX_RPC_MESSAGE_BYTES
import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.windows.GetLastError
import platform.winhttp.*
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong

internal actual fun newUnaryTransport(): UnaryTransport = WinHttpUnaryTransport()

/**
 * Unary calls straight on WinHTTP, not through Ktor's WinHttp engine. That engine closes a request's handle only after
 * removing its status callback, and WinHTTP refuses to do that while the request is waiting for its response
 * (ERROR_WINHTTP_INCORRECT_HANDLE_STATE, 12019), so the engine's cleanup throws before WinHttpCloseHandle and a cancelled or
 * timed-out call keeps its request, and its connection, until the server answers (measured on windows-latest: the
 * connection stayed ESTABLISHED; closing only the session or connection handle does not abort either). Here each call runs
 * the blocking (synchronous) WinHTTP calls on an IO thread and [NativeCall.abort] closes the request handle from the
 * cancelling side, which is WinHTTP's documented way to abort: the blocked call returns at once and the request is cancelled
 * (an HTTP/1.1 connection is closed; with HTTP/2 the stream is reset and the TCP connection stays for other requests).
 * All calls share one WinHTTP session (and so its connection pool); a call never affects another one.
 *
 * Limit: at most [MAX_CONCURRENT_CALLS] (64) unary calls are in flight per process; later calls queue for a free thread,
 * and their callTimeoutMillis keeps running while they queue. A call without a timeout (a long-poll) holds its thread
 * until the server answers or the caller cancels. Calls cancelled while still queued never open a connection.
 */
internal class WinHttpUnaryTransport : UnaryTransport {
    override suspend fun call(url: String, method: String, bytes: ByteArray, headers: Map<String, String>, timeoutMillis: Long?): RpcResponse {
        val verb = method.uppercase()
        // Like OkHttp on the JVM: invalid headers are the caller's bug (IllegalArgumentException), not a transport failure.
        validateRequestHeaders(headers)
        return withCallTimeout(url, verb, timeoutMillis) {
            try {
                val raw = execute(url, verb, bytes, headers)
                rpcResponseFor(url, verb, raw.status, raw.headers, raw.body)
            } catch (e: Throwable) { throw e.toRpcTransportFailure(url, verb) }
        }
    }

    /** The shared session holds nothing per transport. */
    override fun close() {}

    private suspend fun execute(url: String, verb: String, bytes: ByteArray, headers: Map<String, String>): RawResponse =
        suspendCancellableCoroutine { continuation ->
            val call = NativeCall()
            continuation.invokeOnCancellation { call.abort() }
            workers.launch {
                val result = try { Result.success(call.run(url, verb, bytes, headers)) } catch (e: Throwable) { Result.failure(e) }
                // Ignored when the caller has already been cancelled.
                continuation.resumeWith(result)
            }
        }

    private companion object {
        const val MAX_CONCURRENT_CALLS = 64

        /** Each running call blocks one thread (in WinHTTP), so up to [MAX_CONCURRENT_CALLS] calls can be in flight at once. */
        @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
        val workers by lazy { CoroutineScope(SupervisorJob() + newFixedThreadPoolContext(MAX_CONCURRENT_CALLS, "ktbuf-winhttp")) }
    }
}

private class RawResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray)

private const val ERROR_WINHTTP_TIMEOUT = 12002
private const val ERROR_WINHTTP_OPERATION_CANCELLED = 12017
private const val ERROR_INSUFFICIENT_BUFFER = 122
private const val WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL = 133
private const val WINHTTP_PROTOCOL_FLAG_HTTP2 = 1
private const val MAX_REDIRECTS = 20

private const val WINHTTP_OPTION_SECURE_PROTOCOLS_ID = 84
private const val WINHTTP_FLAG_SECURE_PROTOCOL_TLS1_2 = 0x00000800
private const val WINHTTP_FLAG_SECURE_PROTOCOL_TLS1_3 = 0x00002000

private val session: COpaquePointer by lazy {
    val handle = WinHttpOpen(null, WINHTTP_ACCESS_TYPE_DEFAULT_PROXY.convert(), null, null, 0.convert())
        ?: throw IllegalStateException("WinHttpOpen failed (error ${GetLastError()})")
    // TLS 1.2 and 1.3 only. Windows versions without TLS 1.3 reject the 1.3 flag, so retry with 1.2 alone; if that is
    // refused too the system default stays. (Ktor's WinHttp engine leaves the system default unless configured.)
    fun setProtocols(flags: Int): Boolean = memScoped {
        val value = alloc<UIntVar> { this.value = flags.convert() }
        WinHttpSetOption(handle, WINHTTP_OPTION_SECURE_PROTOCOLS_ID.convert(), value.ptr, sizeOf<UIntVar>().convert()) != 0
    }
    if (!setProtocols(WINHTTP_FLAG_SECURE_PROTOCOL_TLS1_2 or WINHTTP_FLAG_SECURE_PROTOCOL_TLS1_3)) setProtocols(WINHTTP_FLAG_SECURE_PROTOCOL_TLS1_2)
    handle
}

/**
 * One call: the blocking WinHTTP work runs in [run] on a worker thread; [abort] may be called from any thread.
 *
 * The request handle is never used after it may have been closed (a closed handle's value can be reissued to another call's
 * WinHttpOpenRequest). [state] arbitrates: the worker touches the handle only inside [step], which moves IDLE to BUSY and
 * back, and [abort] closes the handle itself only when it finds the worker BUSY (inside a blocking call, which then returns
 * with an error). When the worker is IDLE [abort] only marks the call ABORTED, and the worker closes the handle at its next
 * [step] without using it. After a step that was aborted the worker never touches the handle again. The handle is closed
 * exactly once, by whoever takes it from [requestHandle] first.
 */
private class NativeCall {
    private val state = AtomicInt(IDLE)
    private val requestHandle = AtomicLong(0)

    /** Cheap: marks the call aborted; the close itself (which may block in WinHTTP) happens on [closers], not on the cancelling thread. */
    fun abort() {
        while (true) {
            when (state.value) {
                IDLE -> if (state.compareAndSet(IDLE, ABORTED)) return
                BUSY -> if (state.compareAndSet(BUSY, ABORTED)) { closers.launch { closeRequest() }; return }
                else -> return
            }
        }
    }

    private fun closeRequest() {
        val handle = requestHandle.getAndSet(0)
        if (handle != 0L) WinHttpCloseHandle(handle.toCPointer<COpaque>())
    }

    private fun cancelled() = CancellationException("WinHTTP call aborted")

    private fun throwIfAborted() { if (state.value == ABORTED) throw cancelled() }

    /** Runs one WinHTTP operation on the published request handle; throws [CancellationException] instead of returning once aborted. */
    private inline fun <T> step(block: () -> T): T {
        if (!state.compareAndSet(IDLE, BUSY)) { closeRequest(); throw cancelled() }
        val result = try { block() } catch (e: Throwable) {
            // Whatever failed, an abort explains it.
            if (!state.compareAndSet(BUSY, IDLE)) throw cancelled()
            throw e
        }
        if (!state.compareAndSet(BUSY, IDLE)) throw cancelled()
        return result
    }

    fun run(url: String, verb: String, bytes: ByteArray, headers: Map<String, String>): RawResponse {
        throwIfAborted()
        var target = Url(url)
        var method = verb
        var currentHeaders = headers
        var redirects = 0
        while (true) {
            val response = attempt(target, method, bytes, currentHeaders)
            val location = response.headers["location"]
            // Like Ktor's redirect plugin on Linux: only GET and HEAD follow redirects.
            if ((method == "GET" || method == "HEAD") && response.status in REDIRECT_STATUSES && location != null && redirects++ < MAX_REDIRECTS) {
                val next = URLBuilder(target).takeFrom(location).build()
                // Ktor's HttpRedirect (allowHttpsDowngrade = false) hands back the 3xx response itself.
                if (isHttpsDowngrade(target, next)) return response
                currentHeaders = headersForRedirect(currentHeaders, target, next)
                target = next
                continue
            }
            return response
        }
    }

    private fun attempt(url: Url, method: String, bytes: ByteArray, headers: Map<String, String>): RawResponse {
        throwIfAborted()
        val hConnect = WinHttpConnect(session, winHttpHost(url), url.port.convert(), 0.convert()) ?: throw failure("connect")
        try {
            var flags = WINHTTP_FLAG_ESCAPE_DISABLE or WINHTTP_FLAG_ESCAPE_DISABLE_QUERY or WINHTTP_FLAG_NULL_CODEPAGE
            if (url.protocol.isSecure()) flags = flags or WINHTTP_FLAG_SECURE
            val hRequest = WinHttpOpenRequest(hConnect, method, url.fullPath, null, null, null, flags.convert()) ?: throw failure("open request")
            // Published while IDLE: an abort from now on either closes it (worker BUSY) or leaves it to the next step.
            requestHandle.value = hRequest.rawValue.toLong()
            try {
                step { configure(hRequest) }
                val sendBody = method != "GET" && method != "HEAD"
                val header = headers.entries
                    .filter { sendBody || !it.key.equals("Content-Type", ignoreCase = true) }
                    .joinToString("\r\n") { "${it.key}: ${it.value}" }
                val body = if (sendBody) bytes else ByteArray(0)
                step {
                    val sent = body.usePinned { pinned ->
                        WinHttpSendRequest(
                            hRequest, header.ifEmpty { null }, header.length.convert(),
                            if (body.isEmpty()) null else pinned.addressOf(0), body.size.convert(), body.size.convert(), 0.convert(),
                        )
                    }
                    if (sent == 0) throw failure("send request")
                }
                step { if (WinHttpReceiveResponse(hRequest, null) == 0) throw failure("receive response") }
                val status = step { queryStatus(hRequest) }
                val responseHeaders = parseHeaders(step { queryRawHeaders(hRequest) })
                return RawResponse(status, responseHeaders, readBody(hRequest, method, status, responseHeaders))
            } finally {
                closeRequest()
            }
        } finally {
            WinHttpCloseHandle(hConnect)
        }
    }

    private fun configure(hRequest: COpaquePointer) = memScoped {
        // Cookies and redirects are handled by the caller, as with Ktor's engine.
        val disable = alloc<UIntVar> { value = (WINHTTP_DISABLE_COOKIES or WINHTTP_DISABLE_REDIRECTS).convert() }
        WinHttpSetOption(hRequest, WINHTTP_OPTION_DISABLE_FEATURE.convert(), disable.ptr, sizeOf<UIntVar>().convert())
        val protocols = alloc<UIntVar> { value = WINHTTP_PROTOCOL_FLAG_HTTP2.convert() }
        WinHttpSetOption(hRequest, WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL.convert(), protocols.ptr, sizeOf<UIntVar>().convert())
        // resolve, connect; no send/receive timeout (the caller bounds the call; a long-poll may stay silent for a long time).
        WinHttpSetTimeouts(hRequest, 10_000, 60_000, 0, 0)
    }

    private fun queryStatus(hRequest: COpaquePointer): Int = memScoped {
        val code = alloc<UIntVar>()
        val size = alloc<UIntVar> { value = sizeOf<UIntVar>().convert() }
        val flags = WINHTTP_QUERY_STATUS_CODE or WINHTTP_QUERY_FLAG_NUMBER
        if (WinHttpQueryHeaders(hRequest, flags.convert(), null, code.ptr, size.ptr, null) == 0) throw failure("query status")
        code.value.toInt()
    }

    private fun queryRawHeaders(hRequest: COpaquePointer): String = memScoped {
        val size = alloc<UIntVar>()
        if (WinHttpQueryHeaders(hRequest, WINHTTP_QUERY_RAW_HEADERS_CRLF.convert(), null, null, size.ptr, null) == 0 &&
            GetLastError().toInt() != ERROR_INSUFFICIENT_BUFFER) throw failure("query headers length")
        val buffer = allocArray<ShortVar>(size.value.toInt() / 2 + 1)
        if (WinHttpQueryHeaders(hRequest, WINHTTP_QUERY_RAW_HEADERS_CRLF.convert(), null, buffer, size.ptr, null) == 0) throw failure("query headers")
        buffer.toKStringFromUtf16()
    }

    /** Lowercase names, repeated values joined with ", " (as [toRpcHeaderMap] does for Ktor responses). */
    private fun parseHeaders(raw: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (line in raw.split("\r\n").drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            result[name] = result[name]?.let { "$it, $value" } ?: value
        }
        return result
    }

    private fun readBody(hRequest: COpaquePointer, method: String, status: Int, headers: Map<String, String>): ByteArray {
        // A HEAD response (and 204/304) describes a body it does not carry, however long its Content-Length says.
        if (method == "HEAD" || status == 204 || status == 304 || status in 100..199) return ByteArray(0)
        val declared = headers["content-length"]?.toLongOrNull()
        if (declared != null && declared > MAX_RPC_MESSAGE_BYTES) throw ResponseLimitException()
        var data = ByteArray(maxOf(declared?.toInt() ?: 0, 4096))
        var size = 0
        val chunk = ByteArray(64 * 1024)
        memScoped {
            val available = alloc<UIntVar>()
            val read = alloc<UIntVar>()
            while (true) {
                step { if (WinHttpQueryDataAvailable(hRequest, available.ptr) == 0) throw failure("query data") }
                if (available.value == 0u) break
                val wanted = minOf(available.value.toInt(), chunk.size)
                step {
                    val ok = chunk.usePinned { WinHttpReadData(hRequest, it.addressOf(0), wanted.convert(), read.ptr) }
                    if (ok == 0) throw failure("read data")
                }
                val count = read.value.toInt()
                if (count == 0) break
                if (size + count > MAX_RPC_MESSAGE_BYTES) throw ResponseLimitException()
                if (size + count > data.size) data = data.copyOf(maxOf(data.size * 2, size + count))
                chunk.copyInto(data, size, 0, count)
                size += count
            }
        }
        // A body cut short of its Content-Length is a failed transfer, not a smaller answer.
        if (declared != null && size < declared) throw IllegalStateException("WinHTTP response body truncated ($size of $declared bytes)")
        return if (size == data.size) data else data.copyOf(size)
    }

    private fun failure(stage: String): Throwable {
        val code = GetLastError().toInt()
        // The caller is gone (or timed out); nobody reads this, but it must not look like a transport failure.
        if (state.value == ABORTED || code == ERROR_WINHTTP_OPERATION_CANCELLED) return cancelled()
        val message = "WinHTTP $stage failed (error $code)"
        return if (code == ERROR_WINHTTP_TIMEOUT) ConnectTimeoutException(message) else IllegalStateException(message)
    }

    private companion object {
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        const val IDLE = 0
        const val BUSY = 1
        const val ABORTED = 2
        /** Runs the handle closes of aborted calls, off the cancelling thread and off the (possibly saturated) call pool. */
        @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
        val closers by lazy { CoroutineScope(SupervisorJob() + newFixedThreadPoolContext(4, "ktbuf-winhttp-close")) }
    }
}
