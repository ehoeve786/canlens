package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EspImageTest {
    /** An app image as ESP-IDF lays it out: header, segment header, then esp_app_desc_t. */
    private fun image(size: Int = 4096, date: String = "Dec  6 2026", time: String = "21:04:05", magic: Int = 0xABCD5432.toInt()) = ByteArray(size).also { b ->
        b[0] = 0xE9.toByte()
        for (i in 0..3) b[32 + i] = (magic ushr (8 * i)).toByte()
        fun put(at: Int, text: String) = text.toByteArray().copyInto(b, at)
        put(48, "0.3.2"); put(80, "dashkit-firmware"); put(112, time); put(128, date)
    }

    @Test
    fun readsTheAppDescription() {
        val app = EspImage.app(image())!!
        assertEquals("dashkit-firmware", app.project)
        assertEquals("0.3.2", app.version)
        assertEquals("Dec 6 2026 21:04:05", app.build)
        assertNull(EspImage.problem(image()))
    }

    @Test
    fun refusesWhatIsNotAnAppImageOrDoesNotFit() {
        assertNotNull(EspImage.problem(ByteArray(0)))
        assertNotNull(EspImage.problem(image().also { it[0] = 0 }))
        assertNotNull(EspImage.problem(image(magic = 0)))
        assertNotNull(EspImage.problem(image(EspImage.SLOT_BYTES + 1)))
        assertNull(EspImage.problem(image(EspImage.SLOT_BYTES)))
    }

    @Test
    fun matchesTheVLineWithOrWithoutAVersion() {
        val app = EspImage.app(image())!!
        assertTrue(EspImage.sameBuild("Dec  6 2026 21:04:05", app))
        assertTrue(EspImage.sameBuild("Dec 6 2026 21:04:05,0.3.2-079bf65", app))
        assertFalse(EspImage.sameBuild("Dec  5 2026 21:04:05", app))
        assertFalse(EspImage.sameBuild("", app))
    }

    @Test
    fun matchesTheVLineWithACommitAfterTheTime() {
        val app = EspImage.app(image())!!
        assertTrue(EspImage.sameBuild("Dec  6 2026 21:04:05 03b507c", app))
        assertTrue(EspImage.sameBuild("Dec 6 2026 21:04:05 03b507c-dirty", app))
        assertFalse("a real rollback", EspImage.sameBuild("Dec  5 2026 21:04:05 28dca85", app))
        assertFalse(EspImage.sameBuild("Dec  6 2026 21:04:04 03b507c", app))
        assertFalse(EspImage.sameBuild("Dec  6 2026", app))
        val byCommit = EspImage.app(image().also { b -> "03b507c".toByteArray().copyInto(b, 48); b[48 + 7] = 0 })!!
        assertTrue(EspImage.sameBuild("Dec  6 2026 21:04:05 03b507c", byCommit))
        assertFalse("same second, another commit", EspImage.sameBuild("Dec  6 2026 21:04:05 28dca85", byCommit))
    }

    @Test
    fun aBootLinesBuildMatchesTheImage() {
        val app = EspImage.app(image())!!
        val boot = FirmwareLog.boot("I (402) main: boot: reset=3 (software) prev_uptime=812s running=ota_1 state=pending boot=ota_1 last_invalid=none V=Dec  6 2026 21:04:05 03b507c, 12 ms ago")!!
        assertTrue(EspImage.sameBuild(boot.build, app))
        val old = FirmwareLog.boot("I (300) main: boot: reset=4 running=ota_0 state=valid boot=ota_0 last_invalid=ota_1 V=Dec  5 2026 21:04:05,0.3.1")!!
        assertEquals("an older version suffix is kept", "Dec  5 2026 21:04:05,0.3.1", old.build)
        assertFalse(EspImage.sameBuild(old.build, app))
    }

    @Test
    fun hashesAsSha256Hex() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", EspImage.sha256(ByteArray(0)))
    }

    @Test
    fun theStatusCountsBuildAndMetricsLines() {
        val status = DashKitStatus()
        status.read("V,Dec  6 2026 21:04:05")
        status.read("M," + List(DashKitStatus.METRICS.size) { "1" }.joinToString(","))
        assertEquals(1L, status.builds)
        assertEquals(1L, status.metricsLines)
        assertEquals("Dec  6 2026 21:04:05", status.build)
    }
}
