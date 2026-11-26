package com.latenighthack.ktbuf.validate

import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** An instant as protobuf Timestamp fields: seconds since the epoch plus 0..999,999,999 nanos. */
data class EpochTime(val seconds: Long, val nanos: Int)

/**
 * Source of "now" for the timestamp rules `lt_now`, `gt_now` and `within`.
 * Tests can replace [provider] to make those rules deterministic.
 */
object ValidationClock {
    @OptIn(ExperimentalTime::class)
    private val system: () -> EpochTime = {
        val now = Clock.System.now()
        EpochTime(now.epochSeconds, now.nanosecondsOfSecond)
    }

    var provider: () -> EpochTime = system

    fun now(): EpochTime = provider()

    fun reset() {
        provider = system
    }
}
