package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.net.RpcClient
import com.latenighthack.ktbuf.net.RpcMethodSpecifier
import com.latenighthack.ktbuf.net.RpcResponse
import com.latenighthack.ktbuf.net.RpcServerStream
import com.latenighthack.ktbuf.net.StreamTicketProvider
import com.latenighthack.ktbuf.net.DEFAULT_STREAM_TICKET_PARAMETER

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
public expect class HttpRpcClient(serverPath: String, useApiGateway: Boolean = false): RpcClient {
    /**
     * A client whose unary calls may each take up to [callTimeoutMillis] in total (connect, send,
     * wait and read), instead of the platform default (OkHttp waits at most 10 s between reads).
     * Use it for services whose responses legitimately take longer. Streaming calls keep the
     * platform defaults. The two-argument constructor is unchanged.
     */
    constructor(serverPath: String, useApiGateway: Boolean, callTimeoutMillis: Long)

    /**
     * A client that asks [streamTicketProvider] for a fresh single-use ticket on every WebSocket
     * handshake (never for unary calls) and sends it as the [streamTicketParameter] query parameter.
     * A provider failure fails the call with the provider's exception. Passing the parameter name in
     * `additionalParameters` fails the call with INVALID_ARGUMENT. Tickets are never placed in
     * [com.latenighthack.ktbuf.net.RpcResponseException.path] or messages.
     */
    constructor(
        serverPath: String,
        useApiGateway: Boolean,
        streamTicketProvider: StreamTicketProvider?,
        streamTicketParameter: String = DEFAULT_STREAM_TICKET_PARAMETER
    )

    override suspend fun unaryCall(method: RpcMethodSpecifier, headers: Map<String, String>, request: ByteArray): RpcResponse

    override suspend fun serverStreamingCall(
        method: RpcMethodSpecifier,
        block: suspend RpcServerStream.() -> Unit,
        readyCallback: () -> Unit
    )
    override suspend fun serverStreamingCall(method: RpcMethodSpecifier, headers: Map<String, String>, block: suspend RpcServerStream.() -> Unit, readyCallback: () -> Unit)

    /** Reject future calls and cancel every active operation without closing shared HTTP resources. */
    fun close()
    /** Also wait for owned call jobs and their cancellation cleanup. Call outside an active RPC. */
    suspend fun closeAndJoin()

}
