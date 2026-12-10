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
    fun theRateStaysWhatItWasOnceAllIsTaken() {
        steps.start(Step.UPLOAD)
        steps.uploaded(0, 100_000)
        now += 1_000
        steps.uploaded(100_000, 100_000)
        now += 60_000
        assertEquals(100_000.0, steps.snapshot().bytesPerSecond, 0.001)
    }

    @Test
    fun logLinesGoUnderTheStepThatRuns() {
        steps.start(Step.CHECK)
        steps.log("ota: checking")
        steps.start(Step.RESTART)
        steps.log("boot: reset reason 3")
        steps.fail(Step.BUILD, "runs the old build", oldFirmware = true)
        steps.log("after the end")
        val s = steps.snapshot()
        assertEquals(listOf("ota: checking"), s.log(Step.CHECK))
        assertEquals(listOf("boot: reset reason 3"), s.log(Step.RESTART))
        assertEquals(listOf("after the end"), s.log(Step.BUILD))
        assertTrue(s.oldFirmwareRuns)
    }

    @Test
    fun theLogKeepsItsLastLines() {
        steps.start(Step.CHECK)
        repeat(InstallSteps.LOG_LINES + 5) { steps.log("line $it") }
        val log = steps.snapshot().log
        assertEquals(InstallSteps.LOG_LINES, log.size)
        assertEquals("line 5", log.first().second)
    }

    @Test
    fun readsByteLines() {
        assertEquals(16_384L to 900_000L, InstallSteps.bytesLine("B 16384 900000"))
        assertNull(InstallSteps.bytesLine("P 10"))
        assertNull(InstallSteps.bytesLine("B 10 5"))
        assertNull(InstallSteps.bytesLine("B x 5"))
    }

    @Test
    fun theUploadLineSaysHowMuchAndHowLong() {
        steps.start(Step.UPLOAD, "Sending 694 KiB")
        now += 300
        // dashkitd's first report: after the first 16 KiB, so the time counts from the step's start
        steps.uploaded(16_384, 710_656)
        now += 5_500
        steps.uploaded(710_656, 710_656)
        assertEquals("Uploaded 694 KiB in 5.8 s", steps.snapshot().rows[Step.UPLOAD.ordinal].detail)
    }

    @Test
    fun theInstallInOneLine() {
        assertNull("not ended yet", steps.snapshot().summary("0.3.2"))
        steps.commit("79567d3")
        steps.done(Step.STAYS, "Confirmed valid")
        assertEquals("Installed 0.3.2 (79567d3) · confirmed valid", steps.snapshot().summary("0.3.2"))
        assertEquals("the version is the commit: said once", "Installed 79567d3 · confirmed valid", steps.snapshot().summary("79567d3"))

        val kept = InstallSteps { now }.apply { done(Step.STAYS, "Kept running") }
        assertEquals("Installed 0.3.2 · kept running", kept.snapshot().summary("0.3.2"))
        val failed = InstallSteps { now }.apply { fail(Step.BUILD, "It runs Dec  3 2026 22:46:48", oldFirmware = true) }
        assertEquals("New build reported failed · the old firmware still runs", failed.snapshot().summary("0.3.2"))
    }

    @Test
    fun theCommitComesFromTheVLine() {
        assertEquals("79567d3", EspImage.commitOf("Dec 10 2026 03:46:55 79567d3"))
        assertEquals("79567d3-dirty", EspImage.commitOf("Dec 10 2026 03:46:55 79567d3-dirty, 12 ms ago"))
        assertNull(EspImage.commitOf("Dec 10 2026 03:46:55,0.3.2"))
        assertNull(EspImage.commitOf("Dec 10 2026 03:46:55"))
    }
}
