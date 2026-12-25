package com.ahmed.vocalextractor.core.pipeline

import org.junit.Assert.assertEquals
import org.junit.Test

class DurationPolicyTest {
    private val policy = DurationPolicy()

    @Test
    fun acceptsUpToTenMinutes() {
        assertEquals(DurationCheck.Ok, policy.check(1, false))
        assertEquals(DurationCheck.Ok, policy.check(299, false))
        assertEquals(DurationCheck.Ok, policy.check(300, false))
        assertEquals(DurationCheck.Ok, policy.check(599, false))
        assertEquals(DurationCheck.Ok, policy.check(600, false))
    }

    @Test
    fun refusesLongerVideos() {
        assertEquals(DurationCheck.TooLong(601, 600), policy.check(601, false))
        assertEquals(DurationCheck.TooLong(3_600, 600), policy.check(3_600, false))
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
        assertEquals(DurationCheck.Ok, policy.checkDecoded(600L * 44_100, 44_100))
        assertEquals(DurationCheck.Ok, policy.checkDecoded(601L * 44_100, 44_100))
        assertEquals(DurationCheck.TooLong(603, 600), policy.checkDecoded(603L * 44_100, 44_100))
    }
}
