package com.ehoeve.canlens.core

import com.ehoeve.canlens.core.FirmwareLog.Update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareLogTest {
    @Test
    fun readsTheUpdateLines() {
        assertEquals(Update.Begin(705_040, "ota_1"), FirmwareLog.update("I (5120) fw_update: begin: 705040 bytes into ota_1"))
        assertEquals(Update.Written, FirmwareLog.update("I (9001) fw_update: all 705040 bytes written, verifying"))
        assertEquals(Update.Verified("ota_1"), FirmwareLog.update("I (9800) fw_update: verified, next boot: ota_1"))
        assertEquals(Update.Stopped(4096, "esp_ota_write failed (ESP_ERR_INVALID_SIZE)"),
            FirmwareLog.update("E (6000) fw_update: stopped at 4096 of 705040 bytes: esp_ota_write failed (ESP_ERR_INVALID_SIZE)"))
        assertEquals(Update.Restarting(true), FirmwareLog.update("I (9900) can_mgr: USB update: done, restarting"))
        assertEquals(Update.Restarting(false), FirmwareLog.update("W (9900) can_mgr: USB update: done, restarting (answer not sent)"))
        assertNull(FirmwareLog.update("I (1) sport_kd: pedal 30% < 30%"))
    }

    @Test
    fun readsTheBootLine() {
        val boot = FirmwareLog.boot("I (312) main: boot: reset=3 running=ota_1 state=pending boot=ota_1 last_invalid=none V=Dec  7 2026 01:02:03")!!
        assertEquals(3, boot.reset)
        assertEquals("ota_1", boot.running)
        assertEquals("pending", boot.state)
        assertNull(boot.lastInvalid)
        assertEquals("Dec  7 2026 01:02:03", boot.build)
        assertFalse(boot.crashed)
        val rolledBack = FirmwareLog.boot("I (300) main: boot: reset=4 running=ota_0 state=valid boot=ota_0 last_invalid=ota_1 V=Dec  3 2026 22:46:48")!!
        assertEquals("ota_1", rolledBack.lastInvalid)
        assertTrue(rolledBack.crashed)
    }

    @Test
    fun readsTheResetReasonAndTheConfirmation() {
        assertEquals(11, FirmwareLog.resetReason("I (290) main: DashKit firmware starting... (reset reason=11)"))
        assertNull(FirmwareLog.resetReason("I (290) main: reset reason=11"))
        assertTrue(FirmwareLog.confirmed("I (10400) main: app confirmed valid (OTA rollback cleared)"))
        assertEquals("crash (panic)", FirmwareLog.resetName(4))
    }
}
