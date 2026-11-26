package com.latenighthack.ktbuf.conformance

import com.google.protobuf.Duration
import com.google.protobuf.Timestamp
import com.google.protobuf.fromByteArray
import com.google.protobuf.isValid
import com.google.protobuf.ofEpochMillis
import com.google.protobuf.ofEpochSeconds
import com.google.protobuf.ofMillis
import com.google.protobuf.ofSeconds
import com.google.protobuf.toByteArray
import com.google.protobuf.toEpochMillis
import com.google.protobuf.toInstant
import com.google.protobuf.toKotlinDuration
import com.google.protobuf.toProtoDuration
import com.google.protobuf.toProtoTimestamp
import com.latenighthack.ktbuf.conformance.v1.TimeHolder
import com.latenighthack.ktbuf.conformance.v1.fromByteArray
import com.latenighthack.ktbuf.conformance.v1.toByteArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class WellKnownTimeTests {
    private val minSeconds = -62135596800L
    private val maxSeconds = 253402300799L

    @Test fun timestampBoundaries() {
        assertTrue(Timestamp(minSeconds, 0).isValid())
        assertTrue(Timestamp(maxSeconds, 999_999_999).isValid())
        assertFalse(Timestamp(minSeconds - 1, 0).isValid())
        assertFalse(Timestamp(maxSeconds + 1, 0).isValid())
        assertFalse(Timestamp(0, -1).isValid())
        assertFalse(Timestamp(0, 1_000_000_000).isValid())
        assertEquals(minSeconds * 1000, Timestamp(minSeconds, 0).toEpochMillis())
        assertEquals(maxSeconds * 1000 + 999, Timestamp(maxSeconds, 999_999_999).toEpochMillis())
        assertEquals(Timestamp(minSeconds, 0), Timestamp.ofEpochMillis(minSeconds * 1000))
        assertEquals(Timestamp(maxSeconds, 999_000_000), Timestamp.ofEpochMillis(maxSeconds * 1000 + 999))
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochMillis(minSeconds * 1000 - 1) }
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochMillis(maxSeconds * 1000 + 1000) }
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochMillis(Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochMillis(Long.MIN_VALUE) }
    }

    @Test fun timestampNegativeMillisFloor() {
        // 1 ms before the epoch is seconds=-1, nanos=999_000_000.
        assertEquals(Timestamp(-1, 999_000_000), Timestamp.ofEpochMillis(-1))
        assertEquals(-1L, Timestamp(-1, 999_000_000).toEpochMillis())
        // Sub-millisecond nanos round toward negative infinity.
        assertEquals(-1L, Timestamp(-1, 999_999_999).toEpochMillis())
        assertEquals(0L, Timestamp(0, 999_999).toEpochMillis())
    }

    @Test fun timestampOfEpochSecondsNormalises() {
        assertEquals(Timestamp(1, 500_000_000), Timestamp.ofEpochSeconds(0, 1_500_000_000))
        assertEquals(Timestamp(-2, 999_999_999), Timestamp.ofEpochSeconds(0, -1_000_000_001))
        assertEquals(Timestamp(5, 0), Timestamp.ofEpochSeconds(5))
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochSeconds(maxSeconds, 1_000_000_000) }
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochSeconds(Long.MAX_VALUE, 1_000_000_000) }
        assertFailsWith<IllegalArgumentException> { Timestamp.ofEpochSeconds(Long.MIN_VALUE, -1_000_000_000) }
    }

    @Test fun invalidTimestampsAreRejectedByConversions() {
        assertFailsWith<IllegalArgumentException> { Timestamp(maxSeconds + 1, 0).toEpochMillis() }
        assertFailsWith<IllegalArgumentException> { Timestamp(0, -5).toInstant() }
        assertFailsWith<IllegalArgumentException> { Instant.fromEpochSeconds(maxSeconds + 1).toProtoTimestamp() }
        assertFailsWith<IllegalArgumentException> { Instant.fromEpochSeconds(minSeconds - 1).toProtoTimestamp() }
    }

    @Test fun instantRoundTrip() {
        val ts = Timestamp(1_700_000_000, 123_456_789)
        val instant = ts.toInstant()
        assertEquals(1_700_000_000L, instant.epochSeconds)
        assertEquals(123_456_789, instant.nanosecondsOfSecond)
        assertEquals(ts, instant.toProtoTimestamp())
        assertEquals(Timestamp(minSeconds, 0), Timestamp(minSeconds, 0).toInstant().toProtoTimestamp())
        assertEquals(Timestamp(maxSeconds, 999_999_999), Timestamp(maxSeconds, 999_999_999).toInstant().toProtoTimestamp())
    }

    @Test fun durationValidity() {
        val max = 315_576_000_000L
        assertTrue(Duration(max, 999_999_999).isValid())
        assertTrue(Duration(-max, -999_999_999).isValid())
        assertFalse(Duration(max + 1, 0).isValid())
        assertFalse(Duration(-max - 1, 0).isValid())
        assertFalse(Duration(0, 1_000_000_000).isValid())
        assertFalse(Duration(1, -1).isValid())
        assertFalse(Duration(-1, 1).isValid())
        assertTrue(Duration(0, -1).isValid())
        assertTrue(Duration(0, 1).isValid())
    }

    @Test fun negativeDurationsWithNanos() {
        assertEquals(Duration(0, -1_000_000), Duration.ofMillis(-1))
        assertEquals(Duration(-1, -500_000_000), Duration.ofMillis(-1500))
        assertEquals(Duration(1, 500_000_000), Duration.ofMillis(1500))
        assertEquals((-1500).milliseconds, Duration(-1, -500_000_000).toKotlinDuration())
        assertEquals(Duration(-1, -500_000_000), (-1500).milliseconds.toProtoDuration())
        assertEquals(Duration(0, 999_999_999), Duration.ofSeconds(1, -1))
        assertEquals(Duration(0, -999_999_999), Duration.ofSeconds(-1, 1))
        assertEquals(Duration(2, 500_000_000), Duration.ofSeconds(1, 1_500_000_000))
        assertEquals(Duration(-2, -500_000_000), Duration.ofSeconds(-1, -1_500_000_000))
    }

    @Test fun durationConversionsAtBoundaries() {
        val max = 315_576_000_000L
        assertEquals(max.seconds, Duration(max, 0).toKotlinDuration())
        assertEquals(Duration(max, 0), max.seconds.toProtoDuration())
        assertEquals(Duration(-max, 0), (-max).seconds.toProtoDuration())
        assertEquals(Duration.ofMillis(max * 1000), Duration(max, 0))
        assertFailsWith<IllegalArgumentException> { (max + 1).seconds.toProtoDuration() }
        assertFailsWith<IllegalArgumentException> { Duration.ofMillis(max * 1000 + 1000) }
        assertFailsWith<IllegalArgumentException> { Duration.ofMillis(Long.MIN_VALUE) }
        assertFailsWith<IllegalArgumentException> { kotlin.time.Duration.INFINITE.toProtoDuration() }
        assertFailsWith<IllegalArgumentException> { (-kotlin.time.Duration.INFINITE).toProtoDuration() }
        assertFailsWith<IllegalArgumentException> { Duration(max + 1, 0).toKotlinDuration() }
        assertFailsWith<IllegalArgumentException> { Duration(1, -1).toKotlinDuration() }
        assertFailsWith<IllegalArgumentException> { Duration.ofSeconds(Long.MAX_VALUE, 1_000_000_000) }
        assertEquals(Duration(0, 1), kotlin.time.Duration.parse("PT0.000000001S").toProtoDuration())
    }

    @Test fun roundTripViaBytes() {
        val holder = TimeHolder(
            created = Timestamp.ofEpochSeconds(-1, 999_999_999),
            ttl = Duration(-3, -250_000_000)
        )
        val decoded = TimeHolder.fromByteArray(holder.toByteArray())
        assertEquals(holder, decoded)
        assertEquals(holder.created, Timestamp.fromByteArray(holder.created!!.toByteArray()))
        assertEquals(holder.ttl, Duration.fromByteArray(holder.ttl!!.toByteArray()))
        assertTrue(decoded.created!!.isValid())
        assertTrue(decoded.ttl!!.isValid())
    }
}
