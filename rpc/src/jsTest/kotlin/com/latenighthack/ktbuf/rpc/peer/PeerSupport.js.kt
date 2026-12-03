package com.latenighthack.ktbuf.rpc.peer

import com.latenighthack.ktbuf.rpc.isNode

actual fun peerUrl(): String {
    val value = if (isNode) js("process.env.KTBUF_PEER_URL") else js("window.__karma__.config.originalArgs[0]")
    return value as? String ?: error("Missing peer URL: " + if (isNode) "Node environment" else js("JSON.stringify(window.__karma__.config)"))
}
actual val platformCanSendHandshakeHeaders: Boolean = isNode
actual val platformReadsRejectedHandshakeStatus: Boolean = isNode
actual val platformLowercasesResponseHeaderKeys: Boolean = true
actual val platformJoinsRepeatedResponseHeaders: Boolean = true
actual val platformReportsOversizedInboundAsResourceExhausted: Boolean = false
actual val platformConnectsWithoutSelectedStreamProtocol: Boolean = false
actual val platformEndsHalfClosedStreamCleanly: Boolean = isNode
actual val platformMaxOutboundMessageBytes: Int = Int.MAX_VALUE
