package com.latenighthack.ktbuf.conformance

import com.latenighthack.ktbuf.ProtobufEncodeOptions
import com.latenighthack.ktbuf.conformance.v1.*
import kotlin.test.*

class DeterministicEncodeTests {
    private val value = MapHolder(
        ints = linkedMapOf("b" to 2, "a" to 1, "😀" to 4, "｡" to 3),
        messages = linkedMapOf(5 to MapValue(1, "x"), -1 to MapValue(2, "y"), 0 to MapValue(3, "z")),
        enums = linkedMapOf(true to AllTypes.Kind.A, false to AllTypes.Kind.A),
        blobs = linkedMapOf("z" to byteArrayOf(1), "y" to byteArrayOf(2)),
    )

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    @Test fun defaultEncodingKeepsInsertionOrder() {
        // Entries are emitted as inserted: key "b" before "a".
        assertEquals("0a050a016210020a050a0161" + "1001", hex(MapHolder(ints = linkedMapOf("b" to 2, "a" to 1)).toByteArray()))
        assertEquals(hex(MapHolder(ints = linkedMapOf("b" to 2, "a" to 1)).toByteArray()),
            hex(MapHolder(ints = linkedMapOf("b" to 2, "a" to 1)).toByteArray(ProtobufEncodeOptions.Default)))
    }

    @Test fun deterministicSortsEntriesRecursively() {
        val bytes = value.toDeterministicByteArray()
        val decodedEntries = MapHolder.fromByteArray(bytes)
        assertEquals(value, decodedEntries)
        assertContentEquals(bytes, value.toByteArray(ProtobufEncodeOptions.Deterministic))
        // Insertion order of the same logical map must not matter.
        val shuffled = MapHolder(
            ints = linkedMapOf("｡" to 3, "a" to 1, "😀" to 4, "b" to 2),
            messages = linkedMapOf(0 to MapValue(3, "z"), 5 to MapValue(1, "x"), -1 to MapValue(2, "y")),
            enums = linkedMapOf(false to AllTypes.Kind.A, true to AllTypes.Kind.A),
            blobs = linkedMapOf("y" to byteArrayOf(2), "z" to byteArrayOf(1)),
        )
        assertContentEquals(bytes, shuffled.toDeterministicByteArray())
        // Sorted order: ints a, b, U+FF61, U+1F600 (UTF-8 order).
        assertEquals(listOf("a", "b", "｡", "😀"), decodeIntKeys(bytes))
    }

    // Field 1 entries are "0a <len> 0a <klen> <key> 10 <v>"; collect keys in wire order.
    private fun decodeIntKeys(bytes: ByteArray): List<String> {
        val keys = mutableListOf<String>()
        var i = 0
        while (i < bytes.size) {
            val tag = bytes[i++].toInt()
            val len = bytes[i++].toInt()
            if (tag == 0x0a) {
                val klen = bytes[i + 1].toInt()
                keys += bytes.copyOfRange(i + 2, i + 2 + klen).decodeToString()
            }
            i += len
        }
        return keys
    }

    @Test fun oneofAndFieldNumberOrder() {
        val bytes = OneOfHolder(lead = 7, choice = OneOfHolder.OneOfChoice.cInt(9)).toDeterministicByteArray()
        // Ascending numbers: lead (field 1) before the oneof member (field 2).
        assertEquals("08071009", hex(bytes))
        // Default output is unchanged: oneof group first.
        assertEquals("10090807", hex(OneOfHolder(lead = 7, choice = OneOfHolder.OneOfChoice.cInt(9)).toByteArray()))
    }
}
