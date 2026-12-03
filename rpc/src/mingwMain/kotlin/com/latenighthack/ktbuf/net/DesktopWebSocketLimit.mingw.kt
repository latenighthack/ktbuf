package com.latenighthack.ktbuf.net

import com.latenighthack.ktbuf.rpc.MAX_RPC_MESSAGE_BYTES

/** WinHttp has no known large-frame stall; only the protobuf message limit applies. */
internal actual val desktopMaxOutboundWebSocketFrameBytes: Int = MAX_RPC_MESSAGE_BYTES
