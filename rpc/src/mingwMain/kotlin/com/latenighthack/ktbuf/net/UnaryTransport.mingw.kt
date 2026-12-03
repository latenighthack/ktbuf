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
 * cancelling thread, which is WinHTTP's documented way to abort: the blocked call returns at once and the connection drops.
 * All calls share one WinHTTP session (and so its connection pool); a call never affects another one.
 */
internal class WinHttpUnaryTransport : UnaryTransport {
    override suspend fun call(url: String, method: String, bytes: ByteArray, headers: Map<String, String>, timeoutMillis: Long?): RpcResponse {
        val verb = method.uppercase()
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
        /** Each running call blocks one thread (in WinHTTP), so up to 64 calls can be in flight at once. */
        @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
        val workers by lazy { CoroutineScope(SupervisorJob() + newFixedThreadPoolContext(64, "ktbuf-winhttp")) }
    }
}

private class RawResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray)

private const val ERROR_WINHTTP_TIMEOUT = 12002
private const val ERROR_WINHTTP_OPERATION_CANCELLED = 12017
private const val ERROR_INSUFFICIENT_BUFFER = 122
private const val WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL = 133
private const val WINHTTP_PROTOCOL_FLAG_HTTP2 = 1
private const val MAX_REDIRECTS = 20

private val session: COpaquePointer by lazy {
    WinHttpOpen(null, WINHTTP_ACCESS_TYPE_DEFAULT_PROXY.convert(), null, null, 0.convert())
        ?: throw IllegalStateException("WinHttpOpen failed (error ${GetLastError()})")
}

/** One call: the blocking WinHTTP work runs in [run] on a worker thread; [abort] may be called from any thread. */
private class NativeCall {
    private val aborted = AtomicInt(0)
    private val requestHandle = AtomicLong(0)

    fun abort() {
        aborted.value = 1
        closeRequest()
    }

    private fun closeRequest() {
        val handle = requestHandle.getAndSet(0)
        if (handle != 0L) WinHttpCloseHandle(handle.toCPointer<COpaque>())
    }

    fun run(url: String, verb: String, bytes: ByteArray, headers: Map<String, String>): RawResponse {
        var target = Url(url)
        var method = verb
        var redirects = 0
        while (true) {
            val response = attempt(target, method, bytes, headers)
            val location = response.headers["location"]
            // Like Ktor's redirect plugin on Linux: only GET and HEAD follow redirects.
            if ((method == "GET" || method == "HEAD") && response.status in REDIRECT_STATUSES && location != null && redirects++ < MAX_REDIRECTS) {
                target = URLBuilder(target).takeFrom(location).build()
                continue
            }
            return response
        }
    }

    private fun attempt(url: Url, method: String, bytes: ByteArray, headers: Map<String, String>): RawResponse {
        val hConnect = WinHttpConnect(session, url.host, url.port.convert(), 0.convert()) ?: throw failure("connect")
        try {
            var flags = WINHTTP_FLAG_ESCAPE_DISABLE or WINHTTP_FLAG_ESCAPE_DISABLE_QUERY or WINHTTP_FLAG_NULL_CODEPAGE
            if (url.protocol.isSecure()) flags = flags or WINHTTP_FLAG_SECURE
            val hRequest = WinHttpOpenRequest(hConnect, method, url.fullPath, null, null, null, flags.convert()) ?: throw failure("open request")
            requestHandle.value = hRequest.rawValue.toLong()
            // Aborted before the handle was published: nobody closed it.
            if (aborted.value != 0) { closeRequest(); throw CancellationException("WinHTTP call aborted") }
            try {
                configure(hRequest)
                val sendBody = method != "GET" && method != "HEAD"
                val header = headers.entries
                    .filter { sendBody || !it.key.equals("Content-Type", ignoreCase = true) }
                    .joinToString("\r\n") { "${it.key}: ${it.value}" }
                val body = if (sendBody) bytes else ByteArray(0)
                val sent = body.usePinned { pinned ->
                    WinHttpSendRequest(
                        hRequest, header.ifEmpty { null }, header.length.convert(),
                        if (body.isEmpty()) null else pinned.addressOf(0), body.size.convert(), body.size.convert(), 0.convert(),
                    )
                }
                if (sent == 0) throw failure("send request")
                if (WinHttpReceiveResponse(hRequest, null) == 0) throw failure("receive response")
                val status = queryStatus(hRequest)
                val responseHeaders = parseHeaders(queryRawHeaders(hRequest))
                return RawResponse(status, responseHeaders, readBody(hRequest, responseHeaders))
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

    private fun readBody(hRequest: COpaquePointer, headers: Map<String, String>): ByteArray {
        val declared = headers["content-length"]?.toLongOrNull()
        if (declared != null && declared > MAX_RPC_MESSAGE_BYTES) throw ResponseLimitException()
        var data = ByteArray(maxOf(declared?.toInt() ?: 0, 4096))
        var size = 0
        val chunk = ByteArray(64 * 1024)
        memScoped {
            val available = alloc<UIntVar>()
            val read = alloc<UIntVar>()
            while (true) {
                if (WinHttpQueryDataAvailable(hRequest, available.ptr) == 0) throw failure("query data")
                if (available.value == 0u) break
                val wanted = minOf(available.value.toInt(), chunk.size)
                val ok = chunk.usePinned { WinHttpReadData(hRequest, it.addressOf(0), wanted.convert(), read.ptr) }
                if (ok == 0) throw failure("read data")
                val count = read.value.toInt()
                if (count == 0) break
                if (size + count > MAX_RPC_MESSAGE_BYTES) throw ResponseLimitException()
                if (size + count > data.size) data = data.copyOf(maxOf(data.size * 2, size + count))
                chunk.copyInto(data, size, 0, count)
                size += count
            }
        }
        return if (size == data.size) data else data.copyOf(size)
    }

    private fun failure(stage: String): Throwable {
        val code = GetLastError().toInt()
        // The caller is gone (or timed out); nobody reads this, but it must not look like a transport failure.
        if (aborted.value != 0 || code == ERROR_WINHTTP_OPERATION_CANCELLED) return CancellationException("WinHTTP call aborted")
        val message = "WinHTTP $stage failed (error $code)"
        return if (code == ERROR_WINHTTP_TIMEOUT) ConnectTimeoutException(message) else IllegalStateException(message)
    }

    private companion object {
        val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
    }
}
