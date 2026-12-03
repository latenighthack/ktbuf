package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.net.toPath
import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.net.RpcClient
import com.latenighthack.ktbuf.net.RpcMethodSpecifier
import com.latenighthack.ktbuf.net.RpcResponse
import com.latenighthack.ktbuf.net.RpcServerStream
import com.latenighthack.ktbuf.net.StreamTicketProvider

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
public actual class HttpRpcClient actual constructor(private val serverPath: String, private val useApiGateway: Boolean) : RpcClient {
    private var callTimeoutMillis: Long? = null
    actual constructor(serverPath: String, useApiGateway: Boolean, callTimeoutMillis: Long) : this(serverPath, useApiGateway) {
        require(callTimeoutMillis > 0) { "Call timeout must be positive" }
        this.callTimeoutMillis = callTimeoutMillis
    }
    private var streamTicketProvider: StreamTicketProvider? = null
    private var streamTicketParameter: String = DEFAULT_STREAM_TICKET_PARAMETER
    actual constructor(serverPath: String, useApiGateway: Boolean, streamTicketProvider: StreamTicketProvider?, streamTicketParameter: String) : this(serverPath, useApiGateway) {
        require(streamTicketParameter.isNotBlank()) { "Stream ticket parameter must not be blank" }
        this.streamTicketProvider = streamTicketProvider
        this.streamTicketParameter = streamTicketParameter
    }
    private val lifecycle = com.latenighthack.ktbuf.net.RpcClientLifecycle()

    // One Ktor client per HttpRpcClient (WebSockets installed for streaming). It is closed only after the lifecycle
    // is closed and every in-flight call has finished, so a running call never loses its engine.
    // Streaming uses [client]; unary calls use their own transport because Curl cannot abort a silent transfer on
    // coroutine cancellation (see UnaryKtorClient) and Ktor's WinHttp engine cannot abort one either (see WinHttpUnaryTransport).
    private val ownedClient = OwnedKtorClient()
    private val unaryClient = newUnaryTransport()
    private val client: io.ktor.client.HttpClient get() = ownedClient.client
    private val releaser = CoroutineScope(Dispatchers.Default)

    actual fun close() {
        lifecycle.close()
        releaser.launch { lifecycle.awaitDrained(); ownedClient.close(); unaryClient.close() }
    }
    actual suspend fun closeAndJoin() {
        lifecycle.closeAndJoin()
        ownedClient.close()
        unaryClient.close()
    }

    actual override suspend fun unaryCall(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        request: ByteArray
    ): RpcResponse = lifecycle.call {
        checkedRpcMessage(request)
        val base = rpcHttpBaseUrl(serverPath)
        val url = if (useApiGateway) method.toApiGatewayPath(base) else method.toPath(base)
        unaryClient.call(url, "POST", request, mapOf("Content-Type" to "application/proto") + headers, callTimeoutMillis)
    }

    actual override suspend fun serverStreamingCall(method: RpcMethodSpecifier, block: suspend RpcServerStream.() -> Unit, readyCallback: () -> Unit) =
        serverStreamingCall(method, emptyMap(), block, readyCallback)

    actual override suspend fun serverStreamingCall(
        method: RpcMethodSpecifier,
        headers: Map<String, String>,
        block: suspend RpcServerStream.() -> Unit,
        readyCallback: () -> Unit
    ) : Unit = lifecycle.call {
        desktopServerStreamingCall(client, serverPath, useApiGateway, streamTicketProvider, streamTicketParameter, method, headers, block, readyCallback)
    }

}