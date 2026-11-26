package com.latenighthack.ktbuf.validate

// Helpers called by generated `validateInto` functions. Not intended for direct use.

/** Number of Unicode code points (what protovalidate's string `len`, `min_len`, `max_len` count). */
fun String.codePointLength(): Int {
    var count = 0
    var i = 0
    while (i < length) {
        val c = this[i]
        i += if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) 2 else 1
        count++
    }
    return count
}

/** Length of the UTF-8 encoding in bytes. */
fun String.utf8ByteLength(): Int {
    var bytes = 0
    var i = 0
    while (i < length) {
        val c = this[i]
        when {
            c.code < 0x80 -> bytes += 1
            c.code < 0x800 -> bytes += 2
            c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate() -> {
                bytes += 4
                i++
            }
            else -> bytes += 3
        }
        i++
    }
    return bytes
}

fun joinPath(parent: String, name: String): String = if (parent.isEmpty()) name else "$parent.$name"

fun indexPath(path: String, index: Int): String = "$path[$index]"

/** Map entry path as protovalidate renders it: strings are quoted, other keys are bare. */
fun mapKeyPath(path: String, key: Any): String = if (key is String) path + "[" + quoteKey(key) + "]" else "$path[$key]"

private fun quoteKey(key: String): String {
    val sb = StringBuilder("\"")
    for (c in key) {
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c.code < 0x20 || c.code == 0x7f -> sb.append("\\x").append(c.code.toString(16).padStart(2, '0'))
            else -> sb.append(c)
        }
    }
    return sb.append('"').toString()
}

fun ByteArray.startsWithBytes(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

fun ByteArray.endsWithBytes(suffix: ByteArray): Boolean =
    size >= suffix.size && suffix.indices.all { this[size - suffix.size + it] == suffix[it] }

fun ByteArray.containsBytes(needle: ByteArray): Boolean {
    if (needle.isEmpty()) return true
    for (start in 0..(size - needle.size)) {
        if (needle.indices.all { this[start + it] == needle[it] }) return true
    }
    return false
}

/**
 * True when no two elements are equal under IEEE comparison, as in Go protovalidate (which compares
 * floats as float64 map keys): NaN is never equal to anything (not even another NaN) and -0.0 equals 0.0.
 * Runs in O(n) with a hash set of the raw bits, after folding -0.0 into 0.0 and skipping NaN.
 */
fun isUniqueFloats(values: List<Float>): Boolean {
    if (values.size <= 1) return true
    if (values.size <= UNIQUE_LINEAR_THRESHOLD) {
        for (i in values.indices) for (j in i + 1 until values.size) if (values[i] == values[j]) return false
        return true
    }
    val seen = HashSet<Int>(values.size * 2)
    for (v in values) {
        if (v.isNaN()) continue
        if (!seen.add(if (v == 0.0f) 0 else v.toRawBits())) return false
    }
    return true
}

/** See [isUniqueFloats]: NaN never matches and -0.0 equals 0.0. */
fun isUniqueDoubles(values: List<Double>): Boolean {
    if (values.size <= 1) return true
    if (values.size <= UNIQUE_LINEAR_THRESHOLD) {
        for (i in values.indices) for (j in i + 1 until values.size) if (values[i] == values[j]) return false
        return true
    }
    val seen = HashSet<Long>(values.size * 2)
    for (v in values) {
        if (v.isNaN()) continue
        if (!seen.add(if (v == 0.0) 0L else v.toRawBits())) return false
    }
    return true
}

private const val UNIQUE_LINEAR_THRESHOLD = 16

/** Orders (seconds, nanos) pairs, as used by Duration and Timestamp. */
fun compareTime(seconds: Long, nanos: Int, otherSeconds: Long, otherNanos: Int): Int {
    if (seconds != otherSeconds) return if (seconds < otherSeconds) -1 else 1
    return nanos.compareTo(otherNanos)
}

fun isAfterNow(seconds: Long, nanos: Int): Boolean {
    val now = ValidationClock.now()
    return compareTime(seconds, nanos, now.seconds, now.nanos) > 0
}

fun isBeforeNow(seconds: Long, nanos: Int): Boolean {
    val now = ValidationClock.now()
    return compareTime(seconds, nanos, now.seconds, now.nanos) < 0
}

/** `this >= now - within && this <= now + within`. */
fun isWithinNow(seconds: Long, nanos: Int, withinSeconds: Long, withinNanos: Int): Boolean {
    val now = ValidationClock.now()
    val lowerNanos = now.nanos - withinNanos
    val lowerSeconds = now.seconds - withinSeconds + if (lowerNanos < 0) -1 else 0
    val lowerNormalised = if (lowerNanos < 0) lowerNanos + 1_000_000_000 else lowerNanos
    val upperNanos = now.nanos + withinNanos
    val upperSeconds = now.seconds + withinSeconds + if (upperNanos >= 1_000_000_000) 1 else 0
    val upperNormalised = if (upperNanos >= 1_000_000_000) upperNanos - 1_000_000_000 else upperNanos
    return compareTime(seconds, nanos, lowerSeconds, lowerNormalised) >= 0 &&
        compareTime(seconds, nanos, upperSeconds, upperNormalised) <= 0
}
