package com.latenighthack.ktbuf.rpc.peer

import com.latenighthack.ktbuf.net.PlatformHttpClient
import com.latenighthack.ktbuf.net.RpcMethodSpecifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Base URL of the loopback transport peer (rpc/src/testFixtures/transport_peer.py), started by the Gradle test task. */
expect fun peerUrl(): String

/** False only in browsers, which cannot send custom handshake headers and cannot read a rejected WebSocket upgrade. */
expect val platformCanSendHandshakeHeaders: Boolean

/** False in browsers and on Windows: they cannot read the status or headers of a rejected WebSocket upgrade (Ktor's WinHttp engine throws instead of returning the response), so the rejection surfaces as UNAVAILABLE. */
expect val platformReadsRejectedHandshakeStatus: Boolean

/** False on the JVM, Android and Apple: their response-header maps preserve the server's key case. */
expect val platformLowercasesResponseHeaderKeys: Boolean

/** False on the JVM and Android: OkHttp Headers.toMap() keeps only the last value of a repeated response header. */
expect val platformJoinsRepeatedResponseHeaders: Boolean

/** False on Apple (Foundation reports UNKNOWN) and JS (the ws/browser close surfaces as UNAVAILABLE). */
expect val platformReportsOversizedInboundAsResourceExhausted: Boolean

/** False on JS: Node ws and browsers refuse the connection when the server does not select the offered subprotocol. */
expect val platformConnectsWithoutSelectedStreamProtocol: Boolean

/** False in browsers: after a half-close the clean server close surfaces as a transport failure instead of end-of-stream. */
expect val platformEndsHalfClosedStreamCleanly: Boolean

/** Largest single outbound stream message the platform sends reliably; Linux's Curl engine stalls above a few MiB (limit 2 MiB), so it fails fast there. */
expect val platformMaxOutboundMessageBytes: Int

/** The peer keeps its started/cancelled flags for its whole life and is shared by every test task of one build, so ids are unique per run. */
private val runToken = Random.nextLong().toString(36).removePrefix("-")
internal fun uid(id: String) = "$id-$runToken"

internal fun method(name: String, id: String? = null, extra: Map<String, String> = emptyMap()) =
    RpcMethodSpecifier("peer", "Transport", name, (if (id == null) emptyMap() else mapOf("id" to uid(id))) + extra)

/** Runs [body] on a real dispatcher (the peer is a real socket, so virtual time would be wrong). */
internal fun peerTest(timeout: Duration = 20.seconds, body: suspend CoroutineScope.() -> Unit): TestResult =
    runTest(timeout = timeout) { withContext(Dispatchers.Default) { body() } }

/** Peer introspection endpoints, over the plain HTTP client so they are independent of the RPC path under test. */
internal suspend fun peerQuery(kind: String, id: String): String =
    PlatformHttpClient().httpCall("${peerUrl()}/$kind?id=${uid(id)}", "GET", byteArrayOf(), emptyMap()).decodeToString()
