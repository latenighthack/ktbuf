@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.*

/**
 * TLS against HTTPS/WSS loopback peers (transport_peer.py --tls). The test environment installs the peer's test CA into the
 * system trust store (Linux: CA bundle; Windows: CurrentUser Root), so these prove the system store is used, and that an
 * untrusted certificate is rejected. Like the other desktop tests they fail (not skip) when the peer URLs are not provided.
 */
class DesktopTlsTests {
    private fun env(name: String) = checkNotNull(getenv(name)) { "$name not set" }.toKString()
    private val trusted: String get() = env("KTBUF_TLS_PEER_URL")
    private val untrusted: String get() = env("KTBUF_TLS_UNTRUSTED_PEER_URL")
    private fun method(name: String) = RpcMethodSpecifier("peer", "Transport", name, mapOf("id" to "tls-$name"))
    private fun run(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { coroutineScope { block() } } }

    @Test fun peerUrlsAreHttps() {
        assertTrue(trusted.startsWith("https://"), trusted)
        assertTrue(untrusted.startsWith("https://"), untrusted)
    }

    @Test fun httpsUnaryEchoUsesTheSystemTrustStore() = run {
        val client = HttpRpcClient(trusted)
        try { assertContentEquals(byteArrayOf(1, 2, 3), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(1, 2, 3)).data) }
        finally { client.closeAndJoin() }
    }

    @Test fun wssStreamEchoUsesTheSystemTrustStore() = run {
        val client = HttpRpcClient(trusted)
        try {
            client.serverStreamingCall(method("Echo"), {
                for (payload in listOf(byteArrayOf(4, 5), ByteArray(0), ByteArray(70_000) { it.toByte() })) {
                    send(payload)
                    assertContentEquals(payload, receive())
                }
            }, {})
        } finally { client.closeAndJoin() }
    }

    @Test fun wssSchemeBaseUrlAlsoWorks() = run {
        val client = HttpRpcClient(trusted.replace("https://", "wss://"))
        try { assertContentEquals(byteArrayOf(7), client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(7)).data) }
        finally { client.closeAndJoin() }
    }

    @Test fun untrustedCertificateFailsUnaryAsUnavailable() = run {
        val client = HttpRpcClient(untrusted)
        try {
            val failure = assertFailsWith<RpcResponseException> { client.unaryCall(method("Echo"), emptyMap(), byteArrayOf(1)) }
            assertEquals(Codes.UNAVAILABLE, failure.code)
        } finally { client.closeAndJoin() }
    }

    @Test fun untrustedCertificateFailsStreamAsUnavailable() = run {
        val client = HttpRpcClient(untrusted)
        try {
            val failure = assertFailsWith<RpcResponseException> { client.serverStreamingCall(method("Echo"), { receive() }, {}) }
            assertEquals(Codes.UNAVAILABLE, failure.code)
        } finally { client.closeAndJoin() }
    }
}
