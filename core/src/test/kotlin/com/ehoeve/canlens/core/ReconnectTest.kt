package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectTest {
    @Test
    fun waitsLongerAfterEachFailureUpToAMinute() {
        assertEquals(listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L, 60_000L), (1..6).map(Reconnect::delayMs))
        assertEquals(2_000L, Reconnect.delayMs(0))
    }

    @Test
    fun sweepsAtMostOnceAMinute() {
        assertTrue(Reconnect.maySweep(Long.MAX_VALUE))
        assertFalse(Reconnect.maySweep(59_999))
        assertTrue(Reconnect.maySweep(60_000))
    }

    @Test
    fun givesUpAfterTenMinutesWithoutFrames() {
        assertFalse(Reconnect.giveUp(9 * 60_000L))
        assertTrue(Reconnect.giveUp(10 * 60_000L))
    }

    @Test
    fun sensorsRestAfterTenSecondsWithoutCarFrames() {
        assertFalse(Reconnect.sensorsIdle(9_999))
        assertTrue(Reconnect.sensorsIdle(10_000))
    }
}
