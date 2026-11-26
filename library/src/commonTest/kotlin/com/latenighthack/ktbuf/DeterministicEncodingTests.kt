package com.latenighthack.ktbuf

import kotlin.test.*

class DeterministicEncodingTests {
    private fun <K> sorted(keys: List<K>, order: Comparator<K>) = keys.sortedWith(order)

    @Test fun utf8StringOrderDiffersFromUtf16WhereSupplementaryMeetsBmpHigh() {
        val halfwidthStop = "｡"          // U+FF61, UTF-8 EF BD A1
        val grinning = "😀"          // U+1F600, UTF-8 F0 9F 98 80
        // UTF-16 code unit order puts the surrogate pair first; UTF-8 byte order puts U+FF61 first.
        assertTrue(grinning.compareTo(halfwidthStop) < 0)
        assertTrue(ProtoKeyOrder.utf8String.compare(halfwidthStop, grinning) < 0)
        assertTrue(ProtoKeyOrder.utf8String.compare(grinning, halfwidthStop) > 0)
        assertEquals(listOf(halfwidthStop, grinning), sorted(listOf(grinning, halfwidthStop), ProtoKeyOrder.utf8String))
    }

    @Test fun utf8StringOrderMatchesEncodedByteOrder() {
        val samples = listOf("", "a", "ab", "b", "\u007F", "\u0080", "߿", "ࠀ", "퟿", "", "｡",
            "￿", "𐀀", "😀", "􏿿", "a｡", "a😀", "😀a")
        for (x in samples) for (y in samples) {
            val expected = compareBytes(x.encodeToByteArray(), y.encodeToByteArray())
            assertEquals(expected, ProtoKeyOrder.utf8String.compare(x, y).coerceIn(-1, 1), "$x vs $y")
        }
    }

    private fun compareBytes(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d.coerceIn(-1, 1)
        }
        return (a.size - b.size).coerceIn(-1, 1)
    }

    @Test fun integerAndBooleanOrders() {
        assertEquals(listOf(Int.MIN_VALUE, -1, 0, 3, Int.MAX_VALUE),
            sorted(listOf(3, Int.MAX_VALUE, -1, Int.MIN_VALUE, 0), ProtoKeyOrder.signedInt))
        assertEquals(listOf(Long.MIN_VALUE, -1L, 0L, 4294967296L, Long.MAX_VALUE),
            sorted(listOf(Long.MAX_VALUE, 4294967296L, 0L, -1L, Long.MIN_VALUE), ProtoKeyOrder.signedLong))
        assertEquals(listOf(0u, 5u, 0x7FFFFFFFu, 0x80000000u, UInt.MAX_VALUE),
            sorted(listOf(UInt.MAX_VALUE, 0x80000000u, 5u, 0u, 0x7FFFFFFFu), ProtoKeyOrder.unsignedInt))
        assertEquals(listOf(0uL, 1uL, Long.MAX_VALUE.toULong(), Long.MAX_VALUE.toULong() + 1uL, ULong.MAX_VALUE),
            sorted(listOf(ULong.MAX_VALUE, Long.MAX_VALUE.toULong() + 1uL, 1uL, Long.MAX_VALUE.toULong(), 0uL), ProtoKeyOrder.unsignedLong))
        assertEquals(listOf(false, true), sorted(listOf(true, false), ProtoKeyOrder.bool))
    }

    @Test fun entriesForSortsOnlyWhenDeterministic() {
        val map = linkedMapOf("b" to 1, "a" to 2, "c" to 3)
        val plain = ProtobufOutputStream.encode { assertFalse(deterministic); assertEquals(listOf("b", "a", "c"), map.entriesFor(this, ProtoKeyOrder.utf8String).map { it.key }) }
        assertEquals(0, plain.size)
        ProtobufOutputStream.encode(ProtobufEncodeOptions.Deterministic) {
            assertEquals(listOf("a", "b", "c"), map.entriesFor(this, ProtoKeyOrder.utf8String).map { it.key })
        }
        assertEquals(listOf("b", "a", "c"), map.keys.toList()) // source map untouched
    }

    @Test fun deterministicIsInheritedByNestedWriters() {
        val seen = mutableListOf<Boolean>()
        ProtobufOutputStream.encode(ProtobufEncodeOptions.Deterministic) {
            seen += deterministic
            encode(1) { seen += deterministic; encode(2) { seen += deterministic; encode(3) { seen += deterministic } } }
        }
        assertEquals(listOf(true, true, true, true), seen)
        seen.clear()
        ProtobufOutputStream.encode {
            seen += deterministic
            encode(1) { seen += deterministic; encode(2) { seen += deterministic } }
        }
        assertEquals(listOf(false, false, false), seen)
        seen.clear()
        ProtobufOutputStream(ProtobufEncodeOptions.Default.copy(deterministic = true)).apply { write { seen += it.deterministic } }
        ProtobufOutputStream(limits = ProtobufOutputLimits()).apply { write { seen += it.deterministic } }
        assertEquals(listOf(true, false), seen)
    }

    @Test fun limitsInEncodeOptionsStillApply() {
        val options = ProtobufEncodeOptions(ProtobufOutputLimits(maxDepth = 1), deterministic = true)
        assertFailsWith<ProtobufOutputLimitException> {
            ProtobufOutputStream.encode(options) { encode(1) { encode(2) { encode(1, 3) } } }
        }
    }
}
