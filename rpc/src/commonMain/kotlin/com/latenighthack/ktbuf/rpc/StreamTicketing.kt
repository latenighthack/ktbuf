package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.RpcMethodSpecifier
import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.net.StreamTicketProvider
import com.latenighthack.ktbuf.net.appendStreamTicket
import com.latenighthack.ktbuf.proto.Codes

/** [url] is the handshake URL (may carry a ticket); [safeUrl] never does and is the only one used in errors. */
internal class StreamTarget(val url: String, val safeUrl: String)

/**
 * Resolves the handshake URL for one streaming call, asking [provider] for a fresh ticket exactly once.
 * The conflict check runs first so a ticket is not consumed by a call that cannot be sent.
 */
internal suspend fun resolveStreamTarget(
    method: RpcMethodSpecifier,
    safeUrl: String,
    provider: StreamTicketProvider?,
    parameter: String,
): StreamTarget {
    if (provider == null) return StreamTarget(safeUrl, safeUrl)
    if (method.additionalParameters.containsKey(parameter)) {
        throw RpcResponseException(safeUrl, "WS", Codes.INVALID_ARGUMENT,
            "additionalParameters already contains the stream ticket parameter '$parameter'")
    }
    val ticket = provider.ticket(method) ?: return StreamTarget(safeUrl, safeUrl)
    if (ticket.isEmpty()) throw RpcResponseException(safeUrl, "WS", Codes.INVALID_ARGUMENT, "Stream ticket must not be empty")
    return StreamTarget(appendStreamTicket(safeUrl, parameter, ticket), safeUrl)
}
