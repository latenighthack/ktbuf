package com.latenighthack.ktbuf.net

/**
 * Largest single outbound WebSocket message the desktop transport sends; larger ones fail with RESOURCE_EXHAUSTED before
 * anything is written, so the stream stays usable. Linux is limited to 2 MiB by the Curl engine, Windows only by the
 * protobuf message limit.
 */
internal expect val desktopMaxOutboundWebSocketFrameBytes: Int
