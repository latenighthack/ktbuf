package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import io.ktor.http.Url
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.*

/** The pure rules of the direct WinHTTP unary transport (run on every desktop host) and header/body behaviour against the peer. */
@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
class UnaryRequestRulesTests {
    private val peer: String get() = checkNotNull(getenv("KTBUF_PEER_URL")) { "KTBUF_PEER_URL not set" }.toKString()
    private val client = PlatformHttpClient()
    private fun run(block: suspend () -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    @Test fun invalidHeadersAreRejected() {
        for (bad in listOf("a\r\nb: c", "a\nb", "a\rb", "a\u0000b", "café", "中")) {
            assertFailsWith<IllegalArgumentException>("value " + bad.length) { validateRequestHeaders(mapOf("X-A" to bad)) }
        }
        for (bad in listOf("", "X A", "X:A", "X\r\nY", "X\u0000", "Xé", "X(A)")) {
            assertFailsWith<IllegalArgumentException>("name '$bad'") { validateRequestHeaders(mapOf(bad to "v")) }
        }
        validateRequestHeaders(mapOf("X-Caller" to "me", "Content-Type" to "application/x-test; a=b", "X-Tab" to "a\tb", "X-Empty" to ""))
    }

    // Only the direct WinHTTP transport validates; Ktor's Curl path has its own handling.
    @Test fun invalidHeadersFailTheCallWithIllegalArgument() = run {
        if (Platform.osFamily != OsFamily.WINDOWS) return@run
        assertFailsWith<IllegalArgumentException> { client.httpCall("$peer/x", "POST", byteArrayOf(), mapOf("X-A" to "v\r\nInjected: 1")) }
    }

    @Test fun ipv6HostHasNoBrackets() {
        assertEquals("::1", winHttpHost(Url("http://[::1]:8080/x")))
        assertEquals("2001:db8::7", winHttpHost(Url("https://[2001:db8::7]/x")))
        assertEquals("example.com", winHttpHost(Url("http://example.com:81/x")))
        assertEquals("127.0.0.1", winHttpHost(Url("http://127.0.0.1/x")))
    }

    @Test fun redirectRules() {
        val https = Url("https://a.example/x")
        assertTrue(isHttpsDowngrade(https, Url("http://a.example/x")))
        assertFalse(isHttpsDowngrade(Url("http://a.example/x"), https))
        assertFalse(isHttpsDowngrade(https, Url("https://b.example/x")))
        val headers = mapOf("Authorization" to "t", "cookie" to "c", "Proxy-Authorization" to "p", "X-Keep" to "k")
        assertEquals(headers, headersForRedirect(headers, https, Url("https://a.example/y")))
        val kept = mapOf("X-Keep" to "k")
        assertEquals(kept, headersForRedirect(headers, https, Url("https://b.example/x")))
        assertEquals(kept, headersForRedirect(headers, https, Url("https://a.example:8443/x")))
        assertEquals(kept, headersForRedirect(headers, Url("http://a.example/x"), https))
    }

    @Test fun bodyShorterThanContentLengthFails() = run {
        val failure = assertFailsWith<RpcResponseException> { client.httpCall("$peer/api/peer.Transport/Truncated", "POST", byteArrayOf(1), emptyMap()) }
        assertEquals(Codes.UNAVAILABLE, failure.code)
        // The shared transport stays usable.
        assertContentEquals(byteArrayOf(7), client.httpCall("$peer/api/peer.Transport/Echo", "POST", byteArrayOf(7), emptyMap()))
    }

    // Ktor's Curl path forwards credentials across origins; only the direct WinHTTP transport strips them.
    @Test fun crossOriginRedirectDropsCredentials() = run {
        if (Platform.osFamily != OsFamily.WINDOWS) return@run
        val headers = mapOf("Authorization" to "secret", "Cookie" to "c=1", "X-Keep" to "k")
        val sameOrigin = "$peer/api/peer.Transport/ReflectCredentials"
        val sameHop = "$peer/api/peer.Transport/Redirect?to=" + sameOrigin
        assertEquals("secret|c=1|k", client.httpCall(sameHop, "GET", byteArrayOf(), headers).decodeToString())
        val otherHost = sameOrigin.replace("127.0.0.1", "localhost")
        val crossHop = "$peer/api/peer.Transport/Redirect?to=" + otherHost
        assertEquals("-|-|k", client.httpCall(crossHop, "GET", byteArrayOf(), headers).decodeToString())
    }
}
