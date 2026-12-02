package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageShareTest {
    private val frame = byteArrayOf(0x07, 0x29, 0x07, 0, 0x3C, 0x1F, 0, 0)

    @Test fun headerFrameAndDbcBlock() {
        val power = Signal("DIR_elecPower", 0, 11, true, true, 0.5, 0.0, "kW", -1, false)
        val text = MessageShare.text(1, 0x266, "DIR_power", 32652, 100.0, listOf(power), frame, 326.494)
        val lines = text.lines()
        assertEquals("DIR_power · bus 1 · 0x266 · 8 bytes · 32652 frames · 100.0 Hz", lines[0])
        assertEquals("Frame at 326.49 s: 07 29 07 00 3C 1F 00 00", lines[1])
        assertTrue(lines.contains("BO_ 614 DIR_power: 8 XXX"))
        assertTrue(lines.contains(" SG_ DIR_elecPower : 0|11@1- (0.5,0) [0|0] \"kW\" XXX"))
    }

    @Test fun multiplexedSignalsAndValueNamesKept() {
        val mux = Signal("Index", 0, 3, true, false, 1.0, 0.0, "", -1, true)
        val state = Signal("State", 10, 2, true, false, 1.0, 0.0, "", 1, false).also { it.valueNames = mapOf(0L to "OFF", 1L to "ON") }
        val text = MessageShare.text(1, 0x201, "Vitals", 10, 10.0, listOf(mux, state), frame, null)
        assertTrue(text.contains(" SG_ Index M : 0|3@1+"))
        assertTrue(text.contains(" SG_ State m1 : 10|2@1+"))
        assertTrue(text.contains("VAL_ 513 State 0 \"OFF\" 1 \"ON\" ;"))
        // no time: no " at"
        assertTrue(text.lines()[1].startsWith("Frame: "))
    }

    @Test fun noSignalsNoFrame() {
        val text = MessageShare.text(0, 0x123, "Message 123", 5, 1.0, emptyList(), null, null)
        assertTrue(text.contains("8 bytes"))
        assertTrue(text.contains("No signals defined in the DBC."))
        assertFalse(text.contains("Frame"))
        assertFalse(text.contains("BO_"))
    }

    @Test fun extendedIdIsShownRaw() {
        assertEquals("000123AB", MessageShare.hex(CanId.of(0x123AB, true)))
        assertEquals("266", MessageShare.hex(0x266))
    }
}
