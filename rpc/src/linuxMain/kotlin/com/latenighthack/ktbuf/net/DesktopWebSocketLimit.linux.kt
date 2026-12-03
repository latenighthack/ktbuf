package com.latenighthack.ktbuf.net

/**
 * Ktor 3.6.2's Curl engine silently stalls when sending one large WebSocket frame: CurlMultiApiHandler.trySendWebSocketFrame
 * (ktor-client/ktor-client-curl/desktop/src/io/ktor/client/engine/curl/internal/CurlMultiApiHandler.kt) loops on
 * curl_ws_send with an unhandled CURLE_AGAIN (`// TODO: Handle CURLE_AGAIN`), so once the socket buffer fills the send
 * never completes and nothing is reported. Measured against the loopback transport peer (echo round trip, Linux x64 in
 * a container): at 4.6 MB and larger the send always stalls, around 4 MB it stalls intermittently, and even 2.5-3 MiB
 * stalled in 3 of 10 to 8 of 10 runs there; 1, 1.5 and 2 MiB each succeeded 30 of 30 runs. 2 MiB is therefore the
 * limit; anything above fails fast instead of risking a silent hang. A regression test for the stall itself was tried and
 * dropped: it flaked (a stalled curl worker thread outlives the test), so the bug is documented here only. Re-measure
 * with a raw Ktor Curl WebSocket echo before raising the limit after a Ktor upgrade.
 */
internal actual val desktopMaxOutboundWebSocketFrameBytes: Int = 2 * 1024 * 1024
