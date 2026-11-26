package com.latenighthack.ktbuf.validate

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ValidationSupportTests {
    @AfterTest
    fun resetClock() = ValidationClock.reset()

    @Test
    fun codePointsCountSurrogatePairsOnce() {
        assertEquals(0, "".codePointLength())
        assertEquals(3, "hé😀".codePointLength())
        assertEquals(1, "😀".codePointLength())
    }

    @Test
    fun utf8LengthMatchesEncoding() {
        for (s in listOf("", "abc", "é", "€", "😀", "aé€😀z")) {
            assertEquals(s.encodeToByteArray().size, s.utf8ByteLength(), s)
        }
    }

    @Test
    fun pathsMatchProtovalidateFormat() {
        assertEquals("a", joinPath("", "a"))
        assertEquals("a.b", joinPath("a", "b"))
        assertEquals("items[2]", indexPath("items", 2))
        assertEquals("m[\"k\"]", mapKeyPath("m", "k"))
        assertEquals("m[\"a\\\"b\"]", mapKeyPath("m", "a\"b"))
        assertEquals("m[7]", mapKeyPath("m", 7))
        assertEquals("m[true]", mapKeyPath("m", true))
    }

    @Test
    fun byteHelpers() {
        val data = byteArrayOf(1, 2, 3, 4)
        assertTrue(data.startsWithBytes(byteArrayOf(1, 2)))
        assertFalse(data.startsWithBytes(byteArrayOf(2)))
        assertTrue(data.endsWithBytes(byteArrayOf(3, 4)))
        assertTrue(data.containsBytes(byteArrayOf(2, 3)))
        assertFalse(data.containsBytes(byteArrayOf(3, 2)))
        assertTrue(data.containsBytes(ByteArray(0)))
    }

    @Test
    fun nanNeverEqualsItselfForUniqueness() {
        assertTrue(isUniqueDoubles(listOf(Double.NaN, Double.NaN)))
        assertFalse(isUniqueDoubles(listOf(0.0, -0.0)))
    }

    @Test
    fun nowRelativeHelpersUseTheClock() {
        ValidationClock.provider = { EpochTime(1000, 500) }
        assertTrue(isAfterNow(1001, 0))
        assertFalse(isAfterNow(1000, 500))
        assertTrue(isBeforeNow(1000, 499))
        assertTrue(isWithinNow(1060, 500, 60, 0))
        assertFalse(isWithinNow(1060, 501, 60, 0))
        assertTrue(isWithinNow(940, 500, 60, 0))
        assertFalse(isWithinNow(940, 499, 60, 0))
    }

    @Test
    fun exceptionCarriesViolations() {
        val e = ProtoValidationException("M", listOf(Violation("a.b", "string.min_len", "too short"), Violation("", "required", "x")))
        assertEquals("M", e.messageName)
        assertEquals(2, e.violations.size)
        assertTrue(e.message!!.contains("a.b: too short [string.min_len]"))
    }
}
