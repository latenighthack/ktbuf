package com.latenighthack.ktbuf.conformance

import com.latenighthack.ktbuf.conformance.v1.*
import com.latenighthack.ktbuf.validate.EpochTime
import com.latenighthack.ktbuf.validate.ProtoValidationException
import com.latenighthack.ktbuf.validate.ValidationClock
import com.latenighthack.ktbuf.validate.Violation
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

// Compares the generated Kotlin validators with Go protovalidate (see ValidationGoldens.kt):
// every golden is decoded from the bytes Go serialized, validated, and the sorted
// (fieldPath, ruleId) pairs must equal what Go reported.
class ValidationConformanceTests {
    @BeforeTest
    fun fixClock() {
        ValidationClock.provider = { EpochTime(ValidationGoldens.NOW_SECONDS, ValidationGoldens.NOW_NANOS) }
    }

    @AfterTest
    fun restoreClock() = ValidationClock.reset()

    private fun hexBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun validateByType(type: String, bytes: ByteArray): List<Violation> = when (type) {
        "Leaf" -> Leaf.fromByteArray(bytes).validate()
        "Tree" -> Tree.fromByteArray(bytes).validate()
        "NumInt32" -> NumInt32.fromByteArray(bytes).validate()
        "NumInt64" -> NumInt64.fromByteArray(bytes).validate()
        "NumUInt32" -> NumUInt32.fromByteArray(bytes).validate()
        "NumUInt64" -> NumUInt64.fromByteArray(bytes).validate()
        "NumSInt32" -> NumSInt32.fromByteArray(bytes).validate()
        "NumSInt64" -> NumSInt64.fromByteArray(bytes).validate()
        "NumFixed32" -> NumFixed32.fromByteArray(bytes).validate()
        "NumFixed64" -> NumFixed64.fromByteArray(bytes).validate()
        "NumSFixed32" -> NumSFixed32.fromByteArray(bytes).validate()
        "NumSFixed64" -> NumSFixed64.fromByteArray(bytes).validate()
        "NumFloat" -> NumFloat.fromByteArray(bytes).validate()
        "NumDouble" -> NumDouble.fromByteArray(bytes).validate()
        "StrCases" -> StrCases.fromByteArray(bytes).validate()
        "StrPatterns" -> StrPatterns.fromByteArray(bytes).validate()
        "BytesCases" -> BytesCases.fromByteArray(bytes).validate()
        "BoolCases" -> BoolCases.fromByteArray(bytes).validate()
        "EnumCases" -> EnumCases.fromByteArray(bytes).validate()
        "RepeatedCases" -> RepeatedCases.fromByteArray(bytes).validate()
        "MapCases" -> MapCases.fromByteArray(bytes).validate()
        "RequiredCases" -> RequiredCases.fromByteArray(bytes).validate()
        "IgnoreCases" -> IgnoreCases.fromByteArray(bytes).validate()
        "OneofCases" -> OneofCases.fromByteArray(bytes).validate()
        "Outer" -> Outer.fromByteArray(bytes).validate()
        "DurationCases" -> DurationCases.fromByteArray(bytes).validate()
        "TimestampCases" -> TimestampCases.fromByteArray(bytes).validate()
        "NoRules" -> NoRules.fromByteArray(bytes).validate()
        else -> fail("test has no decoder for message type $type")
    }

    private fun sortedPairs(violations: List<Violation>) =
        violations.map { it.fieldPath to it.ruleId }.sortedWith(compareBy({ it.first }, { it.second }))

    @Test
    fun matchesGoProtovalidateForEveryGolden() {
        val failures = mutableListOf<String>()
        for (case in ValidationGoldens.cases) {
            val actual = sortedPairs(validateByType(case.type, hexBytes(case.hex)))
            if (actual != case.violations) {
                failures += "${case.name} (${case.type}):\n  expected ${case.violations}\n  actual   $actual"
            }
        }
        assertTrue(failures.isEmpty(), "${failures.size} of ${ValidationGoldens.cases.size} goldens differ:\n" + failures.take(20).joinToString("\n"))
    }

    @Test
    fun goldensCoverBothAcceptAndReject() {
        assertTrue(ValidationGoldens.cases.any { it.violations.isEmpty() })
        assertTrue(ValidationGoldens.cases.any { it.violations.size > 1 })
        assertTrue(ValidationGoldens.coveredRuleIds.size > 100)
    }

    @Test
    fun validateOrThrowReportsEveryViolation() {
        val message = Leaf(name = "", qty = -1)
        val e = assertFailsWith<ProtoValidationException> { message.validateOrThrow() }
        assertEquals("Leaf", e.messageName)
        assertEquals(listOf("name" to "string.min_len", "qty" to "int32.gte"), sortedPairs(e.violations))
        Leaf(name = "a", qty = 0).validateOrThrow()
    }

    @Test
    fun validationIsNeverImplicit() {
        // Decoding and encoding an invalid message does not run any rule.
        val bytes = Leaf(name = "", qty = -5).toByteArray()
        assertEquals(Leaf(name = "", qty = -5), Leaf.fromByteArray(bytes))
    }
}
