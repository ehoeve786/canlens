package com.ehoeve.canlens.core

import com.ehoeve.canlens.core.InstallSteps.State
import com.ehoeve.canlens.core.InstallSteps.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallStepsTest {
    private var now = 1_000L
    private val steps = InstallSteps { now }

    @Test
    fun startingAStepClosesTheOnesBefore() {
        steps.start(Step.FIND, "Wi-Fi search")
        now += 2_000
        steps.start(Step.UPLOAD)
        val rows = steps.snapshot().rows
        assertEquals(State.DONE, rows[Step.FIND.ordinal].state)
        assertEquals(2_000L, rows[Step.FIND.ordinal].elapsedMs(now))
        assertEquals("Wi-Fi search", rows[Step.FIND.ordinal].detail)
        assertEquals(State.DONE, rows[Step.ACCEPT.ordinal].state)
        assertEquals(State.ACTIVE, rows[Step.UPLOAD.ordinal].state)
        assertEquals(Step.UPLOAD, steps.current())
        assertEquals(State.PENDING, rows[Step.CHECK.ordinal].state)
    }

    @Test
    fun theLastStepFinishes() {
        steps.start(Step.FIND)
        steps.done(Step.STAYS, "M lines 12 s on")
        val s = steps.snapshot()
        assertTrue(s.finished)
        assertNull(s.failed)
        assertTrue(s.rows.all { it.state == State.DONE })
        assertNull(steps.current())
    }

    @Test
    fun aFailureEndsTheInstall() {
        steps.start(Step.UPLOAD)
        steps.fail(Step.CHECK, "O,error bad image")
        steps.start(Step.RESTART)
        val s = steps.snapshot()
        assertTrue(s.finished)
        assertEquals(Step.CHECK, s.failed)
        assertTrue(s.oldFirmwareRuns)
        assertEquals(State.PENDING, s.rows[Step.RESTART.ordinal].state)
        assertEquals("O,error bad image", s.rows[Step.CHECK.ordinal].detail)
    }

    @Test
    fun aFailureAfterTheRestartMayNotLeaveTheOldFirmware() {
        steps.start(Step.RESTART)
        steps.fail(Step.BUILD, "runs another build")
        assertFalse(steps.snapshot().oldFirmwareRuns)
    }

    @Test
    fun uploadRateCountsFromTheFirstReport() {
        steps.start(Step.UPLOAD)
        steps.uploaded(16_384, 1_000_000)
        now += 2_000
        steps.uploaded(216_384, 1_000_000)
        val s = steps.snapshot()
        assertEquals(100_000.0, s.bytesPerSecond, 0.001)
        assertEquals(0.216384f, s.fraction, 0.0001f)
    }

    @Test
    fun readsByteLines() {
        assertEquals(16_384L to 900_000L, InstallSteps.bytesLine("B 16384 900000"))
        assertNull(InstallSteps.bytesLine("P 10"))
        assertNull(InstallSteps.bytesLine("B 10 5"))
        assertNull(InstallSteps.bytesLine("B x 5"))
    }
}
