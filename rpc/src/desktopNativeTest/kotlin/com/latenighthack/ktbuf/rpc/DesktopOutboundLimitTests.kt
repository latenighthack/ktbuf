@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)
package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.net.desktopMaxOutboundWebSocketFrameBytes
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.rpc.peer.method
import com.latenighthack.ktbuf.rpc.peer.peerTest
import com.latenighthack.ktbuf.rpc.peer.peerUrl
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** The Linux Curl engine's outbound WebSocket frame limit (see desktopMaxOutboundWebSocketFrameBytes). */
class DesktopOutboundLimitTests {
    private val isLinux = Platform.osFamily == OsFamily.LINUX

    @Test fun limitIsThreeMiBOnLinuxAndTheProtobufLimitOnWindows() {
        val expected = if (isLinux) 2 * 1024 * 1024 else 16 * 1024 * 1024
        assertEquals(expected, desktopMaxOutboundWebSocketFrameBytes)
    }

    @Test fun sendOverTheLimitFailsFastAndTheStreamStaysUsable() = peerTest(30.seconds) {
        if (!isLinux) return@peerTest
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Echo", "ds-limit-over"), {
                repeat(2) {
                    val failure = assertFailsWith<RpcResponseException> { send(ByteArray(desktopMaxOutboundWebSocketFrameBytes + 1)) }
                    assertEquals(Codes.RESOURCE_EXHAUSTED, failure.code)
                    assertTrue("2 MiB" in failure.errorMessage, failure.errorMessage)
                    send(byteArrayOf(1, 2, 3))
                    assertContentEquals(byteArrayOf(1, 2, 3), receive())
                }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun sendExactlyAtTheLimitSucceeds() = peerTest(30.seconds) {
        val client = HttpRpcClient(peerUrl())
        try {
            client.serverStreamingCall(method("Echo", "ds-limit-at"), {
                val payload = ByteArray(desktopMaxOutboundWebSocketFrameBytes) { (it % 251).toByte() }
                repeat(if (isLinux) 5 else 1) {
                    send(payload)
                    assertContentEquals(payload, receive())
                }
            }, {})
        } finally { client.closeAndJoin() }
    }
}
