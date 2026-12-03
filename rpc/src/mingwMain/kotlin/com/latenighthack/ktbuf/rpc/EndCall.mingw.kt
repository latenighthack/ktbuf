package com.latenighthack.ktbuf.rpc

import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.cancel

/**
 * Ktor 3.6.2's WinHttp WebSocket (io.ktor.client.engine.winhttp.internal.WinHttpWebSocket) completes its job only when that
 * job is cancelled: its send loop waits on `_outgoing.receive()`, and `_outgoing` is cancelled only from the job's
 * completion handler, while a job completes only after its children (that loop) have. Cancelling the session therefore
 * sends the close frame but never ends the call, so `HttpStatement.execute` waits forever for the response job
 * (measured on windows-latest). Cancelling the response's own job tears the socket down (WinHttpWebSocketClose, then
 * WinHttpCloseHandle) and lets `execute` return.
 */
internal actual fun HttpResponse.endCall() = cancel()
