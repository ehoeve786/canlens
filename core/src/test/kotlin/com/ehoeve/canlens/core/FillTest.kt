package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FillTest {
    private fun le(start: Int, size: Int, mux: Int = -1) = Signal("S$start", start, size, true, false, 1.0, 0.0, "", mux, false)
    private fun be(start: Int, size: Int) = Signal("B$start", start, size, false, false, 1.0, 0.0, "", -1, false)
    private val selector = Signal("PAGE", 0, 2, true, false, 1.0, 0.0, "", -1, true)

    @Test fun boundsInBothByteOrders() {
        assertTrue(Fill.fits(le(56, 8), 8, emptyList()))
        assertFalse(Fill.fits(le(57, 8), 8, emptyList()))
        assertFalse(Fill.fits(le(-1, 4), 8, emptyList()))
        assertFalse(Fill.fits(le(0, 0), 8, emptyList()))
        assertTrue(Fill.fits(le(0, 64), 8, emptyList()))
        assertFalse(Fill.fits(le(0, 65), 9, emptyList()))
        // big-endian 7|16: bytes 0 and 1; 15|16 runs into byte 2, past a 2-byte payload
        assertTrue(Fill.fits(be(7, 16), 2, emptyList()))
        assertFalse(Fill.fits(be(15, 16), 2, emptyList()))
        // its start is the top bit: 0|2 takes bit 0 and bit 15, so it needs two bytes
        assertFalse(Fill.fits(be(0, 2), 1, emptyList()))
        assertTrue(Fill.fits(be(0, 2), 2, emptyList()))
    }

    @Test fun overlapIsPerPage() {
        val placed = listOf(selector, le(8, 8, mux = 1))
        assertFalse(Fill.fits(le(1, 4), 8, placed))           // the multiplexor's own bits
        assertFalse(Fill.fits(le(12, 8, mux = 1), 8, placed))  // same page
        assertTrue(Fill.fits(le(12, 8, mux = 2), 8, placed))   // another page
        assertFalse(Fill.fits(le(12, 8), 8, placed))           // unpaged: on page 1 too
        assertFalse(Fill.fits(be(15, 8), 8, placed))           // big-endian 15|8 is byte 1
        assertFalse(Fill.fits(le(16, 8, mux = 4), 8, placed))  // a 2-bit multiplexor has no page 4
        assertFalse(Fill.fits(le(16, 8, mux = 1), 8, listOf(le(0, 2))))  // no multiplexor
        assertFalse(Fill.fits(le(16, 8, mux = 1), 8, listOf(Signal("PAGE", 60, 8, true, false, 1.0, 0.0, "", -1, true))))  // one past the payload
    }

    @Test fun namesStayUnique() {
        assertEquals("UI_speed", Fill.unique("UI_speed", 8, setOf("UI_other")))
        assertEquals("UI_speed8", Fill.unique("UI_speed", 8, setOf("UI_speed")))
        assertNull(Fill.unique("UI_speed", 8, setOf("UI_speed", "UI_speed8")))
    }

    @Test fun labelsCannotEndTheValLine() {
        assertEquals("ON now", Fill.label(" \"ON\"\n now\t"))
        assertEquals(40, Fill.label("x".repeat(99)).length)
    }

    private fun payloads(vararg bytes: Int) = FrameStore.Payloads(IntArray(bytes.size), ByteArray(bytes.size) { bytes[it].toByte() }, 1, bytes.size)

    @Test fun fewFramesOrFlipsCapTheConfidence() {
        val toggling = payloads(*IntArray(60) { it and 1 })
        assertFalse(Fill.few(toggling, le(0, 1), null))
        assertTrue(Fill.few(payloads(*IntArray(40) { it and 1 }), le(0, 1), null))        // < 50 frames
        assertTrue(Fill.few(payloads(*IntArray(60) { if (it < 3) it and 1 else 0 }), le(0, 1), null))  // < 6 flips
        assertEquals(0.3, Fill.confidence(0.9, true), 0.0)
        assertEquals(0.2, Fill.confidence(0.2, true), 0.0)
        assertEquals(0.9, Fill.confidence(0.9, false), 0.0)
        assertEquals(1.0, Fill.confidence(7.0, false), 0.0)
        assertEquals(0.5, Fill.confidence(Double.NaN, false), 0.0)
    }

    @Test fun pagedFlipsCountOnlyTheirPage() {
        // bit 7 is page (bit 0): on page 1 it is always 1, but it flips every frame across pages
        val byte = IntArray(200) { if (it and 1 == 1) 0x81 else 0x00 }
        val mux = Signal("PAGE", 0, 1, true, false, 1.0, 0.0, "", -1, true)
        assertTrue(Fill.few(payloads(*byte), le(7, 1, mux = 1), mux))
        assertFalse(Fill.few(payloads(*byte), le(7, 1), null))
    }
}
