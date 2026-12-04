package com.ehoeve.canlens.core

import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkLogTest {
    @Test
    fun keepsTheLastStepsOldestFirst() {
        val log = LinkLog(3)
        for (i in 1..5) log.add("step $i", i * 1000L)
        assertEquals(listOf("step 3", "step 4", "step 5"), log.steps().map { it.text })
        assertEquals(5L, log.added)
    }

    @Test
    fun linesCarryTheTimeOfDay() {
        val log = LinkLog()
        log.add("connectGatt", 3_723_045L) // 01:02:03.045 UTC
        assertEquals(listOf("01:02:03.045 connectGatt"), log.lines(ZoneOffset.UTC))
        assertEquals("01:02:03.045", LinkLog.clock(3_723_045L, ZoneOffset.UTC))
    }

    @Test(expected = IllegalArgumentException::class)
    fun refusesAnEmptyCapacity() {
        LinkLog(0)
    }
}
