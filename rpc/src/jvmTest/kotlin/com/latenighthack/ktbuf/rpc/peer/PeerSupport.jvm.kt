package com.latenighthack.ktbuf.rpc.peer

actual fun peerUrl(): String = checkNotNull(System.getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }
actual val platformReadsRejectedHandshakeStatus: Boolean = true
actual val platformCanSendHandshakeHeaders: Boolean = true
actual val platformLowercasesResponseHeaderKeys: Boolean = false
actual val platformJoinsRepeatedResponseHeaders: Boolean = false
actual val platformReportsOversizedInboundAsResourceExhausted: Boolean = true
actual val platformConnectsWithoutSelectedStreamProtocol: Boolean = true
actual val platformEndsHalfClosedStreamCleanly: Boolean = true
actual val platformMaxOutboundMessageBytes: Int = Int.MAX_VALUE
