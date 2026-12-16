package com.ahmed.vocalextractor.core.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test

class DurationPolicyTest {
    private val policy = DurationPolicy()

    @Test
    fun acceptsUpToFiveMinutes() {
        assertEquals(DurationCheck.Ok, policy.check(1, false))
        assertEquals(DurationCheck.Ok, policy.check(299, false))
        assertEquals(DurationCheck.Ok, policy.check(300, false))
    }

    @Test
    fun refusesLongerVideos() {
        assertEquals(DurationCheck.TooLong(301, 300), policy.check(301, false))
        assertEquals(DurationCheck.TooLong(3_600, 300), policy.check(3_600, false))
    }

    @Test
    fun refusesLiveStreamsAndUnknownLength() {
        assertEquals(DurationCheck.Live, policy.check(120, true))
        assertEquals(DurationCheck.Live, policy.check(0, true))
        assertEquals(DurationCheck.Unknown, policy.check(0, false))
        assertEquals(DurationCheck.Unknown, policy.check(-1, false))
    }

    @Test
    fun decodedLengthAllowsContainerPadding() {
        assertEquals(DurationCheck.Ok, policy.checkDecoded(300L * 44_100, 44_100))
        assertEquals(DurationCheck.Ok, policy.checkDecoded(301L * 44_100, 44_100))
        assertEquals(DurationCheck.TooLong(303, 300), policy.checkDecoded(303L * 44_100, 44_100))
    }
}
