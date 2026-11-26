package com.latenighthack.ktbuf.conformance

import com.latenighthack.ktbuf.ProtobufDecodeOptions
import com.latenighthack.ktbuf.ProtobufStrictDecodeException
import com.latenighthack.ktbuf.conformance.v1.*
import kotlin.test.*

class StrictDecodeTests {
    // Unknown varint field 99 = 1 (tag 0x98 0x06).
    private val unknown99 = byteArrayOf(0x98.toByte(), 0x06, 0x01)

    private fun lenDelimited(field: Int, body: ByteArray) = tag(field) + byteArrayOf(body.size.toByte()) + body

    private fun tag(field: Int): ByteArray {
        val t = (field shl 3) or 2
        return if (t < 0x80) byteArrayOf(t.toByte()) else byteArrayOf((t and 0x7f or 0x80).toByte(), (t shr 7).toByte())
    }

    private inline fun <reified T : Any> assertStrictRejects(bytes: ByteArray, depth: Int? = null, decode: (ByteArray) -> T) {
        val e = assertFailsWith<ProtobufStrictDecodeException> { decode(bytes) }
        if (depth != null) assertEquals(depth, e.depth)
    }

    @Test fun topLevelUnknownFieldRejected() {
        val bytes = AllTypes(fInt32 = 5).toByteArray() + unknown99
        val e = assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(bytes) }
        assertEquals(99, e.fieldNumber)
        assertEquals(0, e.depth)
    }

    @Test fun nestedUnknownFieldRejected() {
        val inner = AllTypes.Inner(str = "x").toByteArray() + unknown99
        val bytes = lenDelimited(17, inner)
        val e = assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(bytes) }
        assertEquals(1, e.depth)
        // Deeper: Inner.inner_inner (3)
        val deep = lenDelimited(17, lenDelimited(3, unknown99))
        assertEquals(2, assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(deep) }.depth)
    }

    @Test fun unknownFieldInRepeatedMessageElementRejected() {
        val ok = AllTypes.Inner(str = "a").toByteArray()
        val bad = AllTypes.Inner(str = "b").toByteArray() + unknown99
        val bytes = lenDelimited(20, ok) + lenDelimited(20, bad)
        assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(bytes) }
    }

    @Test fun unknownFieldInMapMessageValueRejected() {
        val value = MapValue(id = 1).toByteArray() + unknown99
        val entry = byteArrayOf(0x08, 0x01) + lenDelimited(2, value)
        val bytes = lenDelimited(2, entry)
        assertFailsWith<ProtobufStrictDecodeException> { MapHolder.decodeStrict(bytes) }
        // Lenient decode still succeeds.
        assertEquals(1, MapHolder.fromByteArray(bytes).messages[1]?.id)
    }

    @Test fun unknownFieldInMapEntryRejected() {
        val entry = byteArrayOf(0x08, 0x01, 0x1a, 0x01, 0x07) // key=1, unknown field 3
        val bytes = lenDelimited(2, entry)
        val e = assertFailsWith<ProtobufStrictDecodeException> { MapHolder.decodeStrict(bytes) }
        assertEquals(3, e.fieldNumber)
        assertEquals(1, e.depth)
        // Map entry whose key has the wrong wire type is also rejected.
        assertFailsWith<ProtobufStrictDecodeException> { MapHolder.decodeStrict(lenDelimited(2, byteArrayOf(0x0a, 0x00))) }
    }

    @Test fun wireTypeMismatchForKnownFieldRejected() {
        // field 1 (int32) sent as length-delimited
        val bytes = byteArrayOf(0x0a, 0x01, 0x05)
        assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(bytes) }
        assertContentEquals(bytes, AllTypes.fromByteArray(bytes).toByteArray())
    }

    @Test fun unknownGroupRejected() {
        val group = byteArrayOf(0xa3.toByte(), 0x06, 0x08, 0x01, 0xa4.toByte(), 0x06) // field 100 group
        assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(group) }
    }

    @Test fun unknownEnumValueRejectedOnlyWhenRequested() {
        val bytes = byteArrayOf(0x80.toByte(), 0x01, 0x09) // f_enum (16) = 9, not a declared value
        assertFailsWith<ProtobufStrictDecodeException> { AllTypes.decodeStrict(bytes) }
        val fieldsOnly = ProtobufDecodeOptions(rejectUnknownFields = true)
        assertEquals(9, AllTypes.parseFrom(bytes, fieldsOnly).fEnum.value)
        assertEquals(9, AllTypes.fromByteArray(bytes).fEnum.value)
        // Known enum values pass strict.
        assertEquals(AllTypes.Kind.A, AllTypes.decodeStrict(AllTypes(fEnum = AllTypes.Kind.A).toByteArray()).fEnum)
    }

    @Test fun unknownEnumValueRejectedInMapRepeatedPackedAndOneof() {
        val mapEntry = byteArrayOf(0x08, 0x01, 0x10, 0x09)
        assertFailsWith<ProtobufStrictDecodeException> { MapHolder.decodeStrict(lenDelimited(3, mapEntry)) }
        assertEquals(9, MapHolder.fromByteArray(lenDelimited(3, mapEntry)).enums[true]?.value)

        val packed = lenDelimited(1, byteArrayOf(0x03, 0x09))
        assertFailsWith<ProtobufStrictDecodeException> { EnumShapes.decodeStrict(packed) }
        assertEquals(2, EnumShapes.fromByteArray(packed).kinds.size)
        val unpacked = byteArrayOf(0x08, 0x09)
        assertFailsWith<ProtobufStrictDecodeException> { EnumShapes.decodeStrict(unpacked) }
        val oneof = byteArrayOf(0x10, 0x09)
        assertFailsWith<ProtobufStrictDecodeException> { EnumShapes.decodeStrict(oneof) }
        assertEquals(9, (EnumShapes.fromByteArray(oneof).pick as EnumShapes.OneOfPick.pKind).value.value)
    }

    @Test fun lenientDecodingUnchangedAndStrictMatchesWhenNoUnknowns() {
        val withUnknown = AllTypes(fInt32 = 5).toByteArray() + unknown99
        assertContentEquals(withUnknown, AllTypes.fromByteArray(withUnknown).toByteArray())
        assertContentEquals(withUnknown, AllTypes.parseFrom(withUnknown, ProtobufDecodeOptions.Default).toByteArray())
        val clean = AllTypes(
            fInt32 = 7, fString = "s", fEnum = AllTypes.Kind.B, fInner = AllTypes.Inner(str = "i", anInt = 3),
            rInt32 = listOf(1, 2), rInner = listOf(AllTypes.Inner(str = "q"))
        ).toByteArray()
        assertEquals(AllTypes.fromByteArray(clean), AllTypes.decodeStrict(clean))
    }
}
