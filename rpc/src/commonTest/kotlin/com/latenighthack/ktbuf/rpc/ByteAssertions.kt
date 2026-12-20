package com.latenighthack.ktbuf.rpc

import kotlin.test.fail

/**
 * Asserts that [actual] has the same bytes as [expected], with a short failure message (sizes, FNV-1a hashes and the
 * first differing offset). `assertContentEquals` prints every byte of both arrays: for multi-MiB payloads that message is
 * so large it breaks the test reporters (Kotlin/JS's TeamCity parser drops the rest of the run), hiding other failures.
 */
internal fun assertSameBytes(expected: ByteArray, actual: ByteArray, context: String? = null) {
    if (expected.contentEquals(actual)) return
    val shared = minOf(expected.size, actual.size)
    var first = 0
    while (first < shared && expected[first] == actual[first]) first++
    val prefix = if (context == null) "" else "$context: "
    fail("${prefix}expected ${expected.size} bytes (fnv1a ${fnv1a(expected)}), got ${actual.size} bytes (fnv1a ${fnv1a(actual)}); first difference at offset $first")
}

private fun fnv1a(bytes: ByteArray): String {
    var hash = 0x811c9dc5.toInt()
    for (byte in bytes) hash = (hash xor (byte.toInt() and 0xff)) * 0x01000193
    return hash.toUInt().toString(16).padStart(8, '0')
}
