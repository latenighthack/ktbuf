package com.latenighthack.ktbuf

import com.latenighthack.ktbuf.proto.Codes
import com.latenighthack.ktbuf.wkt.ErrorInfo
import com.latenighthack.ktbuf.wkt.ProtoAny
import com.latenighthack.ktbuf.wkt.RpcStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WellKnownStatusTests {
    private fun String.hex(): ByteArray = ByteArray(length / 2) { ((this[it * 2].digitToInt(16) shl 4) or this[it * 2 + 1].digitToInt(16)).toByte() }
    private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private val info = ErrorInfo("OWNER_MISMATCH", "basket.example", mapOf("b" to "2", "a" to "1"))
    private val second = ErrorInfo("SECOND", "basket.example", mapOf("b" to "2", "a" to "1"))
    private val statusWithInfo = RpcStatus(9, "owner mismatch", listOf(info.toAny()))
    private val statusWithTwo = RpcStatus(9, "owner mismatch", listOf(info.toAny(), second.toAny()))
    private val unknown99 = byteArrayOf(0x98.toByte(), 0x06, 0x01)

    @Test fun encodesEveryGoldenExactly() {
        assertEquals(StatusGoldens.StatusCodeAndMessage, RpcStatus(3, "bad").encode().hex())
        assertEquals(StatusGoldens.StatusWithErrorInfo, statusWithInfo.encode().hex())
        assertEquals(StatusGoldens.ErrorInfoAlone, info.encode().hex())
        assertEquals(StatusGoldens.StatusWithTwoErrorInfos, statusWithTwo.encode().hex())
        assertEquals(StatusGoldens.StatusUnicodeMessage, RpcStatus(2, "héllo ✓").encode().hex())
    }

    @Test fun decodesEveryGolden() {
        assertEquals(RpcStatus(3, "bad"), RpcStatus.decode(StatusGoldens.StatusCodeAndMessage.hex()))
        assertEquals(statusWithInfo, RpcStatus.decode(StatusGoldens.StatusWithErrorInfo.hex()))
        assertEquals(info, ErrorInfo.decode(StatusGoldens.ErrorInfoAlone.hex()))
        assertEquals(statusWithTwo, RpcStatus.decode(StatusGoldens.StatusWithTwoErrorInfos.hex()))
        assertEquals(RpcStatus(2, "héllo ✓"), RpcStatus.decode(StatusGoldens.StatusUnicodeMessage.hex()))
        assertEquals(RpcStatus(2, "héllo ✓"), RpcStatus.decode(StatusGoldens.StatusUnicodeMessage.hex(), ProtobufDecodeOptions.Strict))
    }

    @Test fun errorInfoHelpers() {
        val decoded = RpcStatus.decode(StatusGoldens.StatusWithTwoErrorInfos.hex())
        assertEquals(info, decoded.errorInfo())
        assertEquals(listOf(info, second), decoded.errorInfos())
        assertEquals(Codes.FAILED_PRECONDITION, decoded.codes)
        assertNull(RpcStatus(1234).codes)
        assertNull(RpcStatus(3, "bad").errorInfo())
        assertEquals(emptyList(), RpcStatus(3, "bad").errorInfos())
    }

    @Test fun errorInfoTypeUrl() {
        assertEquals(StatusGoldens.ErrorInfoTypeUrl, ErrorInfo.TYPE_URL)
        assertEquals(StatusGoldens.ErrorInfoTypeUrl, info.toAny().typeUrl)
        assertEquals(info, info.toAny().unpackErrorInfo())
        assertNull(ProtoAny("type.googleapis.com/google.rpc.Other", info.encode()).unpackErrorInfo())
        // Only the last path segment names the type.
        assertEquals(info, ProtoAny("example.com/x/google.rpc.ErrorInfo", info.encode()).unpackErrorInfo())
        assertNull(ProtoAny("type.googleapis.com/not.google.rpc.ErrorInfo", info.encode()).unpackErrorInfo())
    }

    @Test fun metadataSortsByUtf8BytesNotUtf16Units() {
        // U+FF5E is a lone UTF-16 unit 0xFF5E, U+1F600 is the surrogate pair D83D DE00: String.compareTo puts the
        // pair first, while UTF-8 and code point order put U+FF5E first.
        val high = "～"
        val astral = "😀"
        val keys = listOf(astral, high, "b", "a", "")
        val bytes = ErrorInfo(metadata = keys.associateWith { "v" }).encode()
        val order = ErrorInfo.decodeKeys(bytes)
        assertEquals(listOf("", "a", "b", high, astral), order)
        // Insertion order must not matter.
        assertContentEquals(bytes, ErrorInfo(metadata = keys.reversed().associateWith { "v" }).encode())
    }

    private fun ErrorInfo.Companion.decodeKeys(bytes: ByteArray): List<String> {
        val keys = mutableListOf<String>()
        ProtobufInputStream().apply { addBytes(bytes) }.read { r ->
            while (r.nextField()) {
                if (r.currentFieldNumber == 3) keys += r.readField { e ->
                    var k = ""
                    while (e.nextField()) { if (e.currentFieldNumber == 1) k = e.readString() else e.skipField() }
                    k
                } else r.skipField()
            }
        }
        return keys
    }

    @Test fun unknownFieldsRoundTrip() {
        val statusBytes = statusWithInfo.encode() + unknown99
        val status = RpcStatus.decode(statusBytes)
        assertNotNull(status.unknownFields)
        assertContentEquals(unknown99, status.unknownFields)
        assertContentEquals(statusBytes, status.encode())

        val infoBytes = info.encode() + unknown99
        assertContentEquals(infoBytes, ErrorInfo.decode(infoBytes).encode())
        val anyBytes = info.toAny().encode() + unknown99
        assertContentEquals(anyBytes, ProtoAny.decode(anyBytes).encode())
        assertEquals(RpcStatus.decode(statusBytes), RpcStatus.decode(statusBytes))
        assertEquals(RpcStatus.decode(statusBytes).hashCode(), RpcStatus.decode(statusBytes).hashCode())
        assertNotEquals(statusWithInfo, RpcStatus.decode(statusBytes))
    }

    @Test fun strictDecodeRejectsUnknownFieldsAtAnyDepth() {
        assertFailsWith<ProtobufStrictDecodeException> { RpcStatus.decode(RpcStatus(3, "x").encode() + unknown99, ProtobufDecodeOptions.Strict) }
        assertFailsWith<ProtobufStrictDecodeException> { ErrorInfo.decode(info.encode() + unknown99, ProtobufDecodeOptions.Strict) }
        assertFailsWith<ProtobufStrictDecodeException> { ProtoAny.decode(info.toAny().encode() + unknown99, ProtobufDecodeOptions.Strict) }
        // Unknown field inside a detail (depth 1) and inside a metadata entry (depth 1 of ErrorInfo).
        val detail = info.toAny().encode() + unknown99
        val nested = byteArrayOf(0x1a, detail.size.toByte()) + detail
        assertFailsWith<ProtobufStrictDecodeException> { RpcStatus.decode(nested, ProtobufDecodeOptions.Strict) }
        val entry = byteArrayOf(0x0a, 0x01, 0x61) + unknown99
        assertFailsWith<ProtobufStrictDecodeException> {
            ErrorInfo.decode(byteArrayOf(0x1a, entry.size.toByte()) + entry, ProtobufDecodeOptions.Strict)
        }
    }

    @Test fun malformedBytesThrow() {
        // Length exceeds remaining bytes.
        assertFailsWith<Exception> { RpcStatus.decode("12ff".hex()) }
        assertFailsWith<IllegalArgumentException> { RpcStatus.decode("1a05616263".hex()) }
        // Invalid UTF-8 message.
        assertFailsWith<Exception> { RpcStatus.decode("1202c328".hex()) }
        // Truncated varint and invalid tag (field number 0).
        assertFailsWith<Exception> { RpcStatus.decode("0880".hex()) }
        assertFailsWith<IllegalArgumentException> { RpcStatus.decode("0001".hex()) }
        // Nested detail truncated.
        assertFailsWith<Exception> { ErrorInfo.decode("1a05".hex()) }
        assertFailsWith<Exception> { ProtoAny.decode("0a03ab".hex()) }
        // Limits are respected.
        val tiny = ProtobufDecodeOptions(limits = ProtobufLimits(maxMessageBytes = 4))
        assertFailsWith<ProtobufLimitException> { RpcStatus.decode(StatusGoldens.StatusWithErrorInfo.hex(), tiny) }
    }

    @Test fun anyEqualityUsesContent() {
        assertEquals(ProtoAny("t", byteArrayOf(1, 2)), ProtoAny("t", byteArrayOf(1, 2)))
        assertEquals(ProtoAny("t", byteArrayOf(1, 2)).hashCode(), ProtoAny("t", byteArrayOf(1, 2)).hashCode())
        assertNotEquals(ProtoAny("t", byteArrayOf(1, 3)), ProtoAny("t", byteArrayOf(1, 2)))
    }
}
