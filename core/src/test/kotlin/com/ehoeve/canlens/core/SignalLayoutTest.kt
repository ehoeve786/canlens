package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalLayoutTest {
    private val dbc = Dbc.parse(
        """
        VERSION ""

        BO_ 280 DI_systemStatus: 8 XXX
         SG_ little : 0|16@1+ (1,0) [0|0] "" XXX
         SG_ big : 23|16@0+ (0.5,-10) [0|0] "kph" XXX

        BO_ 300 Paged: 8 XXX
         SG_ index M : 0|4@1+ (1,0) [0|0] "" XXX
         SG_ whenOne m1 : 8|8@1+ (2,1) [0|0] "" XXX

        VAL_ 280 big 0 "STOP" 1 "GO" ;
        """.trimIndent(),
        "car.dbc",
    )

    private fun signal(name: String, id: Int = 280) = dbc.messages[id]!!.signals.first { it.name == name }
    private val big get() = signal("big")

    private fun rejected(vararg fields: Pair<String, String>, payload: Int = 8): String = try {
        SignalLayout.apply(big, mapOf(*fields), payload)
        throw AssertionError("accepted ${fields.toMap()}")
    } catch (e: IllegalArgumentException) {
        e.message ?: ""
    }

    @Test fun layoutChangeIsWhatTheLoadedDbcKeeps() {
        val before = big
        val updated = SignalLayout.apply(before, mapOf(
            "start" to "16",
            "length" to "8",
            "order" to "intel",
            "signed" to "1",
            "factor" to "0.1",
            "offset" to "-40",
        ), 8)
        assertEquals("big", updated.name)
        assertEquals("kph", updated.unit)
        assertEquals(mapOf(0L to "STOP", 1L to "GO"), updated.valueNames)
        // the signal already in the DBC is left as it was; the loaded copy is the new one
        assertEquals(23, before.start)
        assertEquals(0.5, before.factor, 0.0)
        val described = SignalLayout.describe(updated).toMap()
        assertEquals(listOf("start", "length", "order", "signed", "factor", "offset"), described.keys.toList())
        assertEquals(16, described["start"])
        assertEquals(8, described["length"])
        assertEquals("intel", described["order"])
        assertEquals(true, described["signed"])
        assertEquals(0.1, described["factor"] as Double, 0.0)
        assertEquals(-40.0, described["offset"] as Double, 0.0)

        val loaded = dbc.withSignal(280, "DI_systemStatus", 8, updated)
        val text = loaded.write()
        assertTrue(text.contains("""SG_ big : 16|8@1- (0.1,-40) [0|0] "kph" XXX"""))
        assertTrue(text.contains("SG_ little : 0|16@1+"))
        val again = Dbc.parse(text, "car.dbc").messages[280]!!.signals.first { it.name == "big" }
        assertEquals(described, SignalLayout.describe(again).toMap())
        assertEquals("STOP", again.valueNames[0])
        assertEquals("GO", again.valueNames[1])
        val little = Dbc.parse(text, "car.dbc").messages[280]!!.signals.first { it.name == "little" }
        assertEquals(0, little.start)
        assertEquals(16, little.size)
        assertTrue(little.littleEndian)
        assertFalse(little.signed)
    }

    @Test fun partialUpdateKeepsOmittedFields() {
        val updated = SignalLayout.apply(big, mapOf("factor" to "2", "t" to "token", "key" to "0:118:big"), 8)
        assertEquals(23, updated.start)
        assertEquals(16, updated.size)
        assertFalse(updated.littleEndian)
        assertFalse(updated.signed)
        assertEquals(2.0, updated.factor, 0.0)
        assertEquals(-10.0, updated.offset, 0.0)
        assertEquals("kph", updated.unit)
        assertEquals("STOP", updated.valueNames[0])
        assertEquals("motorola", SignalLayout.describe(updated).toMap()["order"])
        val text = dbc.withSignal(280, "DI_systemStatus", 8, updated).write()
        assertTrue(text.contains("""SG_ big : 23|16@0+ (2,-10) [0|0] "kph" XXX"""))
        val back = Dbc.parse(text, "car.dbc").messages[280]!!.signals.first { it.name == "big" }
        assertEquals(2.0, back.factor, 0.0)
        assertEquals(-10.0, back.offset, 0.0)
        assertEquals(23, back.start)
        assertEquals("GO", back.valueNames[1])

        // size is the same field as length; a multiplexed signal keeps its page
        val sized = SignalLayout.apply(big, mapOf("size" to "8", "length" to "8"), 8)
        assertEquals(8, sized.size)
        assertEquals(23, sized.start)
        val page = signal("whenOne", 300)
        val moved = SignalLayout.apply(page, mapOf("offset" to "5"), 8)
        assertEquals(1, moved.muxValue)
        assertFalse(moved.isMultiplexor)
        assertEquals(8, moved.start)
        assertEquals(8, moved.size)
        assertEquals(2.0, moved.factor, 0.0)
        assertEquals(5.0, moved.offset, 0.0)
        val parsed = Dbc.parse(dbc.withSignal(300, "Paged", 8, moved).write(), "car.dbc").messages[300]!!
        assertEquals("index", parsed.multiplexor!!.name)
        assertEquals(1, parsed.signals.first { it.name == "whenOne" }.muxValue)
        assertEquals(5.0, parsed.signals.first { it.name == "whenOne" }.offset, 0.0)
    }

    @Test fun orderAndSignedUseEitherVocabulary() {
        for (word in listOf("intel", "little", "le", "1", "little-endian", "Intel"))
            assertTrue(word, SignalLayout.apply(big, mapOf("order" to word), 8).littleEndian)
        for (word in listOf("motorola", "big", "be", "0", "big-endian", "Motorola"))
            assertFalse(word, SignalLayout.apply(big, mapOf("endian" to word), 8).littleEndian)
        assertTrue(SignalLayout.apply(big, mapOf("byteOrder" to "intel", "order" to "little", "endian" to "le"), 8).littleEndian)
        // DBC writes a signed field as @1- and an unsigned one as @1+
        for (word in listOf("1", "true", "yes", "signed", "-"))
            assertTrue(word, SignalLayout.apply(big, mapOf("signed" to word), 8).signed)
        for (word in listOf("0", "false", "no", "unsigned", "+"))
            assertFalse(word, SignalLayout.apply(big, mapOf("signed" to word), 8).signed)
        assertTrue(dbc.withSignal(280, "DI_systemStatus", 8, SignalLayout.apply(big, mapOf("signed" to "-"), 8)).write().contains("SG_ big : 23|16@0-"))
        assertTrue(dbc.withSignal(280, "DI_systemStatus", 8, SignalLayout.apply(big, mapOf("signed" to "+"), 8)).write().contains("SG_ big : 23|16@0+"))
        assertEquals(0.25, SignalLayout.apply(big, mapOf("factor" to "0,25"), 8).factor, 0.0)
        assertEquals(-1.0, SignalLayout.apply(big, mapOf("factor" to "-1"), 8).factor, 0.0)
        // the whole 8-byte frame is a real layout; one bit more is not
        assertEquals(64, SignalLayout.apply(big, mapOf("start" to "0", "length" to "64", "order" to "intel"), 8).size)
    }

    @Test fun invalidParametersLeaveTheSignalUnchanged() {
        val start = big.start
        val factor = big.factor
        val before = dbc.write()
        assertTrue(rejected().contains("give at least one"))
        assertTrue(rejected("t" to "abc", "key" to "0:118:big").contains("give at least one"))
        assertTrue(rejected("start" to "-1").contains("start"))
        assertTrue(rejected("start" to "512").contains("start"))
        assertTrue(rejected("start" to "nope").contains("start"))
        assertTrue(rejected("length" to "0").contains("length"))
        assertTrue(rejected("size" to "65").contains("length"))
        assertTrue(rejected("length" to "1.5").contains("length"))
        assertTrue(rejected("size" to "8", "length" to "9").contains("disagree"))
        assertTrue(rejected("order" to "pdp").contains("order"))
        assertTrue(rejected("order" to "intel", "endian" to "motorola").contains("disagree"))
        assertTrue(rejected("signed" to "maybe").contains("signed"))
        assertTrue(rejected("factor" to "0").contains("factor"))
        assertTrue(rejected("factor" to "0.0").contains("factor"))
        assertTrue(rejected("factor" to "abc").contains("factor"))
        assertTrue(rejected("factor" to " ").contains("factor"))
        assertTrue(rejected("offset" to "nan").contains("offset"))
        assertTrue(rejected("offset" to "Infinity").contains("offset"))
        assertTrue(rejected("start" to "56", "length" to "16", "order" to "intel").contains("does not fit"))
        assertTrue(rejected("start" to "0", "length" to "8", "order" to "motorola", payload = 1).contains("does not fit"))
        assertEquals(start, big.start)
        assertEquals(factor, big.factor, 0.0)
        assertEquals(before, dbc.write())
    }
}
