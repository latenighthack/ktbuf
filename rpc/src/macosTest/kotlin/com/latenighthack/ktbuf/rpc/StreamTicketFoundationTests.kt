@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.latenighthack.ktbuf.rpc
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import platform.posix.getenv
import kotlin.test.*

class StreamTicketFoundationTests {
    private fun peer():String=checkNotNull(getenv("KTBUF_PEER_URL")).toKString()
    private class Counter:StreamTicketProvider{var calls=0;override suspend fun ticket(method:RpcMethodSpecifier):String?="t${++calls}"}
    private suspend fun query(id:String)=HttpRpcClient(peer()).unaryCall(RpcMethodSpecifier("peer","Transport","handshakequery",mapOf("id" to id)),emptyMap(),byteArrayOf()).data.decodeToString()
    private suspend fun drain(client:HttpRpcClient,id:String){
        withTimeout(2000){client.serverStreamingCall(RpcMethodSpecifier("peer","Transport","Burst",mapOf("id" to id)),{
            try{while(true)receive()}catch(_:ClosedReceiveChannelException){}
        },{})}
    }
    @Test fun eachStreamingCallSendsAFreshTicketAndUnaryCallsSendNone() = runBlocking<Unit> {
        val provider=Counter();val client=HttpRpcClient(peer(),false,provider)
        client.unaryCall(RpcMethodSpecifier("peer","Transport","Echo",mapOf("id" to "mac-ticket-unary")),emptyMap(),byteArrayOf(1))
        assertEquals(0,provider.calls)
        drain(client,"mac-ticket-1");drain(client,"mac-ticket-2")
        assertEquals(2,provider.calls)
        assertEquals("id=mac-ticket-1&ktbuf-ticket=t1",query("mac-ticket-1"))
        assertEquals("id=mac-ticket-2&ktbuf-ticket=t2",query("mac-ticket-2"))
        assertEquals("",query("mac-ticket-unary"))
    }
    @Test fun errorsNeverCarryTheTicket() = runBlocking<Unit> {
        val client=HttpRpcClient(peer(),false,StreamTicketProvider{"secret-ticket"})
        for(route in listOf("FailHandshake","Error")){
            val failure=assertFailsWith<RpcResponseException>(route){withTimeout(2000){client.serverStreamingCall(RpcMethodSpecifier("peer","Transport",route,mapOf("id" to "mac-ticket-$route")),{receive()},{})}}
            assertFalse("secret-ticket" in failure.path);assertFalse("secret-ticket" in failure.toString())
        }
    }
    @Test fun conflictingAdditionalParameterIsInvalidArgument() = runBlocking<Unit> {
        val provider=Counter()
        val failure=assertFailsWith<RpcResponseException>{HttpRpcClient(peer(),false,provider).serverStreamingCall(RpcMethodSpecifier("peer","Transport","Burst",mapOf("ktbuf-ticket" to "mine")),{receive()},{})}
        assertEquals(Codes.INVALID_ARGUMENT,failure.code);assertEquals(0,provider.calls)
    }
}
