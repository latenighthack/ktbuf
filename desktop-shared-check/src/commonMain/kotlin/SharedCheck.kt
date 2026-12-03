@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

import com.latenighthack.ktbuf.net.*
import com.latenighthack.ktbuf.rpc.*
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.fflush
import platform.posix.fprintf
import platform.posix.stderr

private fun method(id: String) = RpcMethodSpecifier("peer", "Transport", "Echo", mapOf("id" to id))

private fun check(label: String, block: suspend () -> Unit): Int = try {
    runBlocking { withTimeout(30_000) { block() } }
    0
} catch (t: Throwable) {
    fprintf(stderr, "%s failed: %s\n", label, t.toString())
    fflush(stderr)
    1
}

private suspend fun stream(url: String, id: String) {
    val client = HttpRpcClient(url)
    try {
        client.serverStreamingCall(method(id), {
            for (payload in listOf(byteArrayOf(4, 5), ByteArray(0), ByteArray(70_000) { it.toByte() })) {
                send(payload)
                check(payload.contentEquals(receive())) { "echo mismatch" }
            }
        }, {})
    } finally { client.closeAndJoin() }
}

/** One Echo WebSocket stream (ws:// or wss://, derived from the base URL scheme). Returns 0 on success, 1 on failure. */
@CName("ktbuf_check_stream")
fun ktbufCheckStream(url: CPointer<ByteVar>?): Int = check("stream") { stream(url!!.toKString(), "shared-stream") }

/** One Echo unary call over http:// or https://. Returns 0 on success, 1 on failure. */
@CName("ktbuf_check_unary")
fun ktbufCheckUnary(url: CPointer<ByteVar>?): Int = check("unary") {
    val client = HttpRpcClient(url!!.toKString())
    try {
        val reply = client.unaryCall(method("shared-unary"), emptyMap(), byteArrayOf(1, 2, 3)).data
        check(reply.contentEquals(byteArrayOf(1, 2, 3))) { "unary echo mismatch" }
    } finally { client.closeAndJoin() }
}
