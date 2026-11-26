package com.latenighthack.ktbuf.rpc
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Runs on Node and in ChromeHeadless against the Python peer, which records each handshake's query string. */
class StreamTicketRegressionTests {
    private class Counter : StreamTicketProvider {
        var calls = 0
        override suspend fun ticket(method: RpcMethodSpecifier): String? = "t${++calls}"
    }
    private suspend fun handshakeQuery(id: String): String =
        HttpRpcClient(testPeerUrl()).unaryCall(RpcMethodSpecifier("peer", "Transport", "handshakequery", mapOf("id" to id)), emptyMap(), byteArrayOf()).data.decodeToString()
    private suspend fun drain(client: HttpRpcClient, id: String) {
        withTimeout(4000) {
            client.serverStreamingCall(RpcMethodSpecifier("peer", "Transport", "Burst", mapOf("id" to id)), {
                try { while (true) receive() } catch (_: ClosedReceiveChannelException) {}
            }, {})
        }
    }

    @Test fun eachStreamingCallSendsAFreshTicketAndUnaryCallsSendNone() = runTest(timeout = 10.seconds) { withContext(Dispatchers.Default) {
        val provider = Counter()
        val client = HttpRpcClient(testPeerUrl(), false, provider)
        client.unaryCall(RpcMethodSpecifier("peer", "Transport", "Echo", mapOf("id" to "ticket-unary")), emptyMap(), byteArrayOf(1))
        assertEquals(0, provider.calls)
        drain(client, "ticket-1")
        drain(client, "ticket-2")
        assertEquals(2, provider.calls)
        assertEquals("id=ticket-1&ktbuf-ticket=t1", handshakeQuery("ticket-1"))
        assertEquals("id=ticket-2&ktbuf-ticket=t2", handshakeQuery("ticket-2"))
        assertEquals("", handshakeQuery("ticket-unary"))
    } }

    @Test fun errorsNeverCarryTheTicket() = runTest(timeout = 10.seconds) { withContext(Dispatchers.Default) {
        for (route in listOf("FailHandshake", "Error")) {
            val client = HttpRpcClient(testPeerUrl(), false, StreamTicketProvider { "secret-ticket" })
            val failure = assertFailsWith<RpcResponseException>(route) {
                withTimeout(4000) { client.serverStreamingCall(RpcMethodSpecifier("peer", "Transport", route, mapOf("id" to "ticket-$route")), { receive() }, {}) }
            }
            assertFalse("secret-ticket" in failure.path, failure.path)
            assertFalse("secret-ticket" in failure.toString(), failure.toString())
            assertEquals("id=ticket-$route&ktbuf-ticket=secret-ticket", handshakeQuery("ticket-$route"), route)
        }
    } }

    @Test fun conflictingAdditionalParameterIsInvalidArgument() = runTest(timeout = 10.seconds) { withContext(Dispatchers.Default) {
        val provider = Counter()
        val failure = assertFailsWith<RpcResponseException> {
            HttpRpcClient(testPeerUrl(), false, provider).serverStreamingCall(
                RpcMethodSpecifier("peer", "Transport", "Burst", mapOf("ktbuf-ticket" to "mine")), { receive() }, {})
        }
        assertEquals(Codes.INVALID_ARGUMENT, failure.code)
        assertEquals(0, provider.calls)
    } }
}
