package com.latenighthack.ktbuf.rpc
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Inbound stream frames that the transport has read but the caller has not received yet, bounded by [maxFrames] frames
 * and [maxBytes] bytes.
 *
 * Transports that can stop reading their socket use [send], which suspends while the buffer is full; not reading is what
 * applies flow control (TCP backpressure) to the server. Transports that cannot pause (browser WebSocket) use [offer], which
 * fails instead of waiting. A frame larger than [maxBytes] is never admitted, so callers check the per-message limit first.
 */
internal class RpcInboundBuffer(private val maxBytes: Long = MAX_RPC_MESSAGE_BYTES.toLong(), private val maxFrames: Int = 64) {
    // Compared by identity, so every update is a distinct value and wakes waiters.
    private class State(val frames: Int, val bytes: Long, val closed: Boolean)

    private val channel = Channel<ByteArray>(Channel.UNLIMITED)
    private val state = MutableStateFlow(State(0, 0, false))

    val queuedFrames: Int get() = state.value.frames
    val queuedBytes: Long get() = state.value.bytes
    val isClosed: Boolean get() = state.value.closed

    private fun State.fits(size: Long) = frames < maxFrames && size <= maxBytes - bytes

    /** Admits [bytes] without waiting; false if the buffer is full or closed. */
    fun offer(bytes: ByteArray): Boolean {
        val size = bytes.size.toLong()
        while (true) {
            val current = state.value
            if (current.closed || !current.fits(size)) return false
            if (state.compareAndSet(current, State(current.frames + 1, current.bytes + size, false))) break
        }
        if (channel.trySend(bytes).isSuccess) return true
        release(size)
        return false
    }

    /**
     * Waits until [bytes] fits and queues it. Returns false, without queueing, if the buffer is closed or cancelled first
     * (including while waiting), so a blocked producer always wakes when the stream ends.
     */
    suspend fun send(bytes: ByteArray): Boolean {
        val size = bytes.size.toLong()
        require(size <= maxBytes) { "Frame exceeds the inbound byte limit" }
        while (true) {
            val current = state.first { it.closed || it.fits(size) }
            if (current.closed) return false
            if (state.compareAndSet(current, State(current.frames + 1, current.bytes + size, false))) break
        }
        if (channel.trySend(bytes).isSuccess) return true
        release(size)
        return false
    }

    suspend fun receive(): ByteArray = channel.receive().also { release(it.size.toLong()) }

    private fun release(size: Long) = state.update { State(it.frames - 1, it.bytes - size, it.closed) }

    /** Ends input: queued frames can still be received, then [cause] (or end of stream) is reported. */
    fun close(cause: Throwable? = null) {
        state.update { State(it.frames, it.bytes, true) }
        channel.close(cause)
    }

    /** Ends input and discards queued frames. */
    fun cancel() {
        state.update { State(it.frames, it.bytes, true) }
        channel.cancel()
    }
}
