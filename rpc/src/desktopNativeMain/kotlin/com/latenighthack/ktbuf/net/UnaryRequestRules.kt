package com.latenighthack.ktbuf.net

import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.isSecure

/*
 * Pure request/redirect rules of the direct WinHTTP unary transport. They live here (not in mingwMain) so they are unit
 * tested on every desktop host.
 */

/**
 * Rejects headers an HTTP/1.1 message cannot carry, with the IllegalArgumentException OkHttp's `Headers.headersOf` throws on
 * the JVM: names must be non-empty RFC 7230 tokens (printable ASCII without separators; OkHttp itself accepts 0x21..0x7e),
 * values must be tab or printable ASCII (so CR, LF, NUL and non-ASCII are refused, which also prevents header injection).
 */
internal fun validateRequestHeaders(headers: Map<String, String>) {
    for ((name, value) in headers) {
        require(name.isNotEmpty()) { "name is empty" }
        for ((i, c) in name.withIndex()) {
            require(c in '!'..'~' && c !in HEADER_SEPARATORS) {
                "Unexpected char 0x${c.code.toString(16).padStart(2, '0')} at $i in header name: $name"
            }
        }
        for ((i, c) in value.withIndex()) {
            require(c == '\t' || c in ' '..'~') {
                "Unexpected char 0x${c.code.toString(16).padStart(2, '0')} at $i in $name value"
            }
        }
    }
}

private const val HEADER_SEPARATORS = "()<>@,;:\\\"/[]?={} "

/** The host string for WinHttpConnect: Ktor may or may not keep the brackets of an IPv6 literal; WinHTTP wants none. */
internal fun winHttpHost(url: Url): String = url.host.removePrefix("[").removeSuffix("]")

/** True when [to] is a different origin (scheme, host or port) than [from]. */
internal fun changesOrigin(from: Url, to: Url): Boolean =
    from.protocol != to.protocol || !from.host.equals(to.host, ignoreCase = true) || from.port != to.port

/** An https to http redirect; Ktor's HttpRedirect (allowHttpsDowngrade = false) returns the 3xx response as is instead of following it. */
internal fun isHttpsDowngrade(from: Url, to: Url): Boolean = from.protocol.isSecure() && to.protocol == URLProtocol.HTTP

private val CREDENTIAL_HEADERS = listOf("authorization", "cookie", "proxy-authorization")

/** Headers for the next hop: credentials are dropped when the redirect changes scheme, host or port. */
internal fun headersForRedirect(headers: Map<String, String>, from: Url, to: Url): Map<String, String> =
    if (!changesOrigin(from, to)) headers else headers.filterKeys { key -> CREDENTIAL_HEADERS.none { it.equals(key, ignoreCase = true) } }
