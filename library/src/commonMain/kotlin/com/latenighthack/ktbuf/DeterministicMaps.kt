package com.latenighthack.ktbuf

/**
 * Key orderings used for deterministic map encoding. They match Go's deterministic marshal:
 * bool false < true, signed integers numerically, unsigned integers numerically unsigned
 * (UInt/ULong, which Kotlin already orders unsigned), and strings by UTF-8 byte order.
 */
object ProtoKeyOrder {
    val signedInt: Comparator<Int> = Comparator { a, b -> a.compareTo(b) }
    val signedLong: Comparator<Long> = Comparator { a, b -> a.compareTo(b) }
    val unsignedInt: Comparator<UInt> = Comparator { a, b -> a.compareTo(b) }
    val unsignedLong: Comparator<ULong> = Comparator { a, b -> a.compareTo(b) }
    val bool: Comparator<Boolean> = Comparator { a, b -> a.compareTo(b) }

    /**
     * Orders strings the way their UTF-8 encodings compare bytewise, without allocating.
     * UTF-8 byte order equals code point order, which differs from UTF-16 code unit order only
     * when supplementary characters (surrogates) meet U+E000..U+FFFF. Lone surrogates are not
     * valid in protobuf strings and are not specially handled.
     */
    val utf8String: Comparator<String> = Comparator { a, b -> compareUtf8(a, b) }

    private fun compareUtf8(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        for (i in 0 until n) {
            val x = a[i].code
            val y = b[i].code
            if (x != y) {
                // Move surrogates above U+E000..U+FFFF so code unit order matches code point order.
                val fx = if (x >= 0xD800) (if (x >= 0xE000) x - 0x800 else x + 0x2000) else x
                val fy = if (y >= 0xD800) (if (y >= 0xE000) y - 0x800 else y + 0x2000) else y
                return fx.compareTo(fy)
            }
        }
        return a.length.compareTo(b.length)
    }
}

/**
 * Entries to write for this map: the live insertion-ordered entries normally, or a copy sorted by
 * [comparator] when [writer] is deterministic. No sorting cost is paid in the default mode.
 */
fun <K, V> Map<K, V>.entriesFor(writer: ProtobufWriter, comparator: Comparator<K>): Collection<Map.Entry<K, V>> =
    if (writer.deterministic && size > 1) entries.sortedWith { x, y -> comparator.compare(x.key, y.key) } else entries
