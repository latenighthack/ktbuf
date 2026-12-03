package com.latenighthack.ktbuf.rpc
import com.latenighthack.ktbuf.conformance.v1.AllTypes
import com.latenighthack.ktbuf.conformance.v1.ConformanceServiceRpc
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Runs on Node and in ChromeHeadless (cross-origin), against the real Ktor fixture (peer-based cases live in the shared peer suite). */
class StatusDetailsRegressionTests {
    @Test fun ktorServerExposesDetailsHeaderToBrowsersThroughItsOwnCorsHeaders() = runTest(timeout = 8.seconds) { withContext(Dispatchers.Default) {
        // The fixture installs CORS without exposeHeader, so only the production server's own
        // Access-Control-Expose-Headers lets the browser read grpc-status-details-bin.
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(strictServerUrl())).unary(AllTypes(fString = "details")) }
        assertEquals(Codes.FAILED_PRECONDITION, failure.code)
        assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
    } }

    @Test fun serverStreamingErrorDetailsReachTheClientFromKtor() = runTest(timeout = 8.seconds) { withContext(Dispatchers.Default) {
        val failure = assertFailsWith<RpcResponseException> { ConformanceServiceRpc(HttpRpcClient(strictServerUrl())).serverStream(AllTypes(fString = "details")).toList() }
        assertEquals(Codes.FAILED_PRECONDITION, failure.code)
        assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
    } }

    @Test fun ktorHandshakeRejectionDetailsReachNodeOnly() = runTest(timeout = 8.seconds) { withContext(Dispatchers.Default) {
        // The peer-rejection half of this case is in the shared peer suite. Only Node can send the custom header that
        // makes the Ktor fixture's context processor reject the upgrade (rejectStreamingHandshakes = true); browsers
        // cannot, so there is nothing to assert for them here.
        if (!isNode) return@withContext
        val ktor = assertFailsWith<RpcResponseException> {
            HttpRpcClient(strictServerUrl()).serverStreamingCall(
                RpcMethodSpecifier("conformance.v1", "ConformanceRejecting", "ServerStream"), mapOf("x-reject" to "1"), { receive() }, {}
            )
        }
        assertEquals(Codes.UNAUTHENTICATED, ktor.code)
        assertEquals("OWNER_MISMATCH", ktor.status?.errorInfo()?.reason)
    } }

    @Test fun defaultModeAuthFailureSurfacesAsUnauthenticatedWithDetailsViaTheMarker() = runTest(timeout = 8.seconds) { withContext(Dispatchers.Default) {
        // Browsers cannot send custom headers, so the fixture also rejects on a "reject" stream ticket. The default
        // route upgrades and closes with 4016 plus a marker, which browsers can read.
        val failure = assertFailsWith<RpcResponseException> {
            HttpRpcClient(strictServerUrl(), false, StreamTicketProvider { "reject" }).serverStreamingCall(
                RpcMethodSpecifier("conformance.v1", "Conformance", "ServerStream"), { receive() }, {}
            )
        }
        assertEquals(Codes.UNAUTHENTICATED, failure.code)
        assertEquals("OWNER_MISMATCH", failure.status?.errorInfo()?.reason)
    } }

    @Test fun optInHandshakeRejectionIsInvisibleToBrowsersButNotNode() = runTest(timeout = 8.seconds) { withContext(Dispatchers.Default) {
        val failure = assertFailsWith<RpcResponseException> {
            HttpRpcClient(strictServerUrl(), false, StreamTicketProvider { "reject" }).serverStreamingCall(
                RpcMethodSpecifier("conformance.v1", "ConformanceRejecting", "ServerStream"), { receive() }, {}
            )
        }
        if (isNode) assertEquals(Codes.UNAUTHENTICATED, failure.code) else assertEquals(Codes.UNAVAILABLE, failure.code)
    } }
}
