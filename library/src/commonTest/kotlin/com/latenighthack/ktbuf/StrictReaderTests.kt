package com.latenighthack.ktbuf

import kotlin.test.*

class StrictReaderTests {
    private fun strict(bytes: ByteArray, options: ProtobufDecodeOptions = ProtobufDecodeOptions.Strict, block: (ProtobufReader) -> Unit) {
        val stream = ProtobufInputStream(options)
        stream.addBytes(bytes)
        stream.read(block)
    }

    private val unknowns = mapOf(
        "varint" to "0801",
        "fixed32" to "0d01000000",
        "fixed64" to "090100000000000000",
        "len" to "0a026869",
        "group" to "0b080104".let { "0b0801" + "0c" }
    )

    @Test fun strictRejectsEveryWireTypeAtTopLevel() {
        for ((name, hex) in unknowns) {
            val e = assertFailsWith<ProtobufStrictDecodeException>(name) {
                strict(hex.hexToBytes()) { r -> assertTrue(r.nextField()); r.skipField() }
            }
            assertEquals(1, e.fieldNumber, name)
            assertEquals(0, e.depth, name)
        }
    }

    @Test fun strictRejectsNestedViaReadField() {
        for ((name, hex) in unknowns) {
            val inner = hex.hexToBytes()
            val outer = byteArrayOf(0x12, inner.size.toByte()) + inner
            val e = assertFailsWith<ProtobufStrictDecodeException>(name) {
                strict(outer) { r ->
                    assertTrue(r.nextField())
                    assertTrue(r.rejectUnknownFields)
                    r.readField { n -> assertTrue(n.rejectUnknownFields); n.nextField(); n.skipField() }
                }
            }
            assertEquals(1, e.depth, name)
        }
    }

    @Test fun defaultReaderUnchanged() {
        for ((name, hex) in unknowns) {
            val bytes = hex.hexToBytes()
            strict(bytes, ProtobufDecodeOptions.Default) { r ->
                assertFalse(r.rejectUnknownFields)
                assertTrue(r.nextField())
                assertContentEquals(bytes, r.skipField(), name)
            }
            decode(bytes) { r -> assertTrue(r.nextField()); assertContentEquals(bytes, r.skipField(), name) }
        }
    }

    @Test fun unknownEnumHookOnlyThrowsWhenEnabled() {
        strict(ByteArray(0), ProtobufDecodeOptions(rejectUnknownFields = true)) { it.rejectUnknownEnum(1, 9) }
        assertFailsWith<ProtobufStrictDecodeException> {
            strict(ByteArray(0), ProtobufDecodeOptions(rejectUnknownEnumValues = true)) { it.rejectUnknownEnum(1, 9) }
        }
    }

    @Test fun limitsStillApplyThroughOptions() {
        assertFailsWith<ProtobufLimitException> {
            strict(ByteArray(20), ProtobufDecodeOptions(limits = ProtobufLimits(maxMessageBytes = 10))) {}
        }
    }
}
