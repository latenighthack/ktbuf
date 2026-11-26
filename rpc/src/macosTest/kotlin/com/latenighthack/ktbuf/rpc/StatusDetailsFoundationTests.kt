@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.latenighthack.ktbuf.rpc
import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.*

class StatusDetailsFoundationTests {
    private fun peer():String=checkNotNull(getenv("KTBUF_PEER_URL")).toKString()
    private fun method(name:String)=RpcMethodSpecifier("peer","Transport",name)
    @Test fun unaryDetailsHeaderReachesTheException() = runBlocking<Unit> {
        val failure=assertFailsWith<RpcResponseException>{withTimeout(2000){HttpRpcClient(peer()).unaryCall(method("Error"),emptyMap(),byteArrayOf())}}
        assertEquals(Codes.ALREADY_EXISTS,failure.code)
        assertEquals("OWNER_MISMATCH",failure.status?.errorInfo()?.reason)
    }
    @Test fun malformedGarbageAndMismatchedDetailsDegradeToCodeOnly() = runBlocking<Unit> {
        for(name in listOf("MalformedDetails","GarbageDetails","MismatchedDetails")) {
            val failure=assertFailsWith<RpcResponseException>(name){withTimeout(2000){HttpRpcClient(peer()).unaryCall(method(name),emptyMap(),byteArrayOf())}}
            assertEquals(Codes.ALREADY_EXISTS,failure.code,name);assertNull(failure.status,name)
        }
    }
    @Test fun handshakeRejectionDetailsAreDecoded() = runBlocking<Unit> {
        val failure=assertFailsWith<RpcResponseException>{withTimeout(2000){HttpRpcClient(peer()).serverStreamingCall(method("FailHandshake"),{receive()},{})}}
        assertEquals(Codes.PERMISSION_DENIED,failure.code)
        assertEquals("OWNER_MISMATCH",failure.status?.errorInfo()?.reason)
    }
    @Test fun statusMarkerBeforeTheCloseBecomesTheStatus() = runBlocking<Unit> {
        val failure=assertFailsWith<RpcResponseException>{withTimeout(2000){HttpRpcClient(peer()).serverStreamingCall(method("Error"),{receive()},{})}}
        assertEquals(Codes.INTERNAL,failure.code)
        assertEquals("OWNER_MISMATCH",failure.status?.errorInfo()?.reason)
    }
}
