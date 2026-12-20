package com.latenighthack.ktbuf.rpc

import com.latenighthack.ktbuf.*
import com.latenighthack.ktbuf.bytes.ByteArrayLimitException
import com.latenighthack.ktbuf.net.RpcResponseException
import com.latenighthack.ktbuf.proto.Codes
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlin.test.*

class OutputLimitRetryTests {
    @Test fun deterministicLocalEncodingLimitsAreNeverRetried() = runTest {
        for (failure in listOf(ProtobufOutputLimitException("output"), ProtobufLimitException("input"), ByteArrayLimitException("buffer"))) {
            var calls = 0
            val caught = assertFailsWith<IllegalArgumentException> { repeatWithBackoff(retryLimit = 3) { calls++; throw failure } }
            assertSame(failure, caught); assertEquals(1, calls)
        }
        assertTrue(BackoffContext.DEFAULT_EXCEPTION_HANDLER(RpcResponseException("", "POST", Codes.RESOURCE_EXHAUSTED, "temporary quota")))
    }
    @Test fun normalInboundCloseDrainsFramesThenReportsTypedEndOfStream() = runTest {
        val input = RpcInboundBuffer(8, 2)
        assertTrue(input.offer(byteArrayOf(1)))
        input.close()
        assertContentEquals(byteArrayOf(1), input.receive())
        assertFailsWith<ClosedReceiveChannelException> { input.receive() }
    }

    @Test fun inboundSendWaitsForRoomInsteadOfFailing() = runTest {
        val input = RpcInboundBuffer(8, 2)
        assertTrue(input.send(byteArrayOf(1)))
        assertTrue(input.send(byteArrayOf(2)))
        assertFalse(input.offer(byteArrayOf(3)), "the frame bound is reached")
        val waiting = async { input.send(byteArrayOf(3)) }
        yield()
        assertFalse(waiting.isCompleted, "send waits while the buffer is full")
        assertContentEquals(byteArrayOf(1), input.receive())
        assertTrue(waiting.await())
        assertContentEquals(byteArrayOf(2), input.receive())
        assertContentEquals(byteArrayOf(3), input.receive())
        // Byte bound: 6 + 4 > 8 waits until the first frame is received.
        assertTrue(input.send(ByteArray(6)))
        val large = async { input.send(ByteArray(4)) }
        yield()
        assertFalse(large.isCompleted)
        assertEquals(6, input.receive().size)
        assertTrue(large.await())
        assertEquals(4, input.receive().size)
    }

    @Test fun closingTheInboundBufferReleasesAWaitingSender() = runTest {
        for (end in listOf<(RpcInboundBuffer) -> Unit>({ it.close() }, { it.cancel() }, { it.close(IllegalStateException("failed")) })) {
            val input = RpcInboundBuffer(8, 1)
            assertTrue(input.send(byteArrayOf(1)))
            val waiting = async { input.send(byteArrayOf(2)) }
            yield()
            assertFalse(waiting.isCompleted)
            end(input)
            assertFalse(waiting.await(), "a sender blocked by flow control must wake when the call ends")
            assertFalse(input.send(byteArrayOf(3)))
        }
    }
}
