package com.ehoeve.canlens.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoDecodeTest {
    /** The checksum test as it was before each frame's sum was taken once: which of the three sums byte [at] is, or null. */
    private fun checksumBefore(id: Int, p: FrameStore.Payloads, at: Int): String? {
        val idSum = (id and 0xFF) + (id ushr 8 and 0xFF)
        var teslaSum = 0; var plainSum = 0; var xor = 0
        var varies = false
        for (k in 0 until p.size) {
            var sum = 0
            var x = 0
            for (b in 0 until p.length) if (b != at) { val v = p.data[k * p.length + b].toInt() and 0xFF; sum += v; x = x xor v }
            val actual = p.data[k * p.length + at].toInt() and 0xFF
            if (actual == (sum + idSum) and 0xFF) teslaSum++
            if (actual == sum and 0xFF) plainSum++
            if (actual == x) xor++
            if (actual != p.data[at].toInt() and 0xFF) varies = true
        }
        if (!varies) return null
        val needed = p.size - p.size / 100
        return when {
            teslaSum >= needed -> "Tesla"
            plainSum >= needed -> "the sum of the other bytes"
            xor >= needed -> "the XOR"
            else -> null
        }
    }

    @Test fun checksumsComeOutAsBefore() {
        val id = 0x257
        // byte 1 is the checksum of the other four, of each kind, now and then wrong in [broken] of 1000 frames
        for (kind in listOf("tesla", "plain", "xor")) for (broken in listOf(0, 5, 10, 11, 30)) {
            val store = FrameStore()
            var noise = 17
            for (i in 0 until 1000) {
                noise = noise * 1103515245 + 12345
                val body = intArrayOf(i and 15, noise ushr 8 and 0xFF, noise ushr 16 and 0xFF, noise ushr 24 and 0xFF)
                var check = when (kind) {
                    "tesla" -> body.sum() + (id and 0xFF) + (id ushr 8)
                    "plain" -> body.sum()
                    else -> body.reduce { a, b -> a xor b }
                } and 0xFF
                if (i % 97 == 3 && i / 97 < broken || i >= 1000 - (broken - 11).coerceAtLeast(0)) check = check xor 0x5A
                store.frame(i * 20_000L, 0, id, byteArrayOf(body[0].toByte(), check.toByte(), body[1].toByte(), body[2].toByte(), body[3].toByte()), 0, 5)
            }
            val before = checksumBefore(id, store.payloads(store.messages[0]), 1)
            val now = AutoDecode.run(store, { null }, emptyList()).singleOrNull { it.signal.name == "CHECKSUM_8" }
            if (before == null) assertNull("$kind, $broken wrong", now)
            else assertTrue("$kind, $broken wrong: ${now?.evidence}", now != null && before in now.evidence)
            if (broken <= 10) assertTrue("$kind, $broken wrong", before != null)
        }
    }

    @Test fun readingsWithACommaOrAUnicodeMinus() {
        assertEquals("soc" to 21.5, AutoDecode.reading("soc=21,5"))
        assertEquals("temp" to -3.5, AutoDecode.reading("temp = −3,5"))
        assertEquals("temp" to -2.0, AutoDecode.reading("temp=–2"))
        assertEquals("range" to -312.0, AutoDecode.reading("range = -312"))
        assertEquals("soc" to 78.5, AutoDecode.reading("soc = 78.5"))
        assertNull(AutoDecode.reading("door open"))
        assertNull(AutoDecode.reading("soc = 7,"))
    }

    @Test fun readingsThatOnlyFollowTheClockNeedARoundScale() {
        val store = FrameStore()
        var noise = 7
        for (i in 0 until 1000) {
            noise = noise * 1103515245 + 12345
            val odometer = 1000 + i
            store.frame(i * 20_000L, 0, 0x300, byteArrayOf(odometer.toByte(), (odometer shr 8).toByte(), (noise ushr 16).toByte()), 0, 3)
            store.frame(i * 20_000L + 5, 0, 0x310, byteArrayOf((Math.abs(i % 200 - 100) + 20).toByte()), 0, 1)
        }
        fun at(frame: Int) = frame * 200 + 3
        // rises in step with the time, at a scale no encoding has (0.5286 a step): the odometer fits it, and so would any trend
        val trend = listOf(50, 250, 480, 700, 950).map { at(it) to 11.1 + it * 0.5286 }
        assertTrue(Analysis.findByValue(store, trend, (950 - 50) * 0.5286 * 0.02, 3).any { it.message.id == 0x300 })
        assertTrue(AutoDecode.fromReadings(store, { null }, mapOf("energy" to trend)).isEmpty())
        // up and down: the same odd scale is believed (odd and even values, or the field without its low bit fits too)
        val wave = listOf(10, 61, 130, 171, 240).map { at(it) to 3.3 + (Math.abs(it % 200 - 100) + 20) * 0.537 }
        val found = AutoDecode.fromReadings(store, { null }, mapOf("level" to wave)).first()
        assertEquals(0x310, found.message.id)
        assertEquals(0.537, found.signal.factor, 1e-6)
        assertEquals(0.8, found.confidence, 0.0)
    }

    @Test fun payloadsOfManyMessagesInOnePassAreThoseOfEach() {
        val store = FrameStore()
        // over a chunk's edge; the same id on two buses, and a message whose frames are sometimes shorter
        for (i in 0 until FrameStore.CAPACITY + 5000) {
            when (i % 5) {
                0, 1 -> store.frame(i * 100L, 0, 0x100, byteArrayOf(i.toByte(), (i shr 8).toByte(), 3), 0, 3)
                2 -> store.frame(i * 100L, 1, 0x100, byteArrayOf(i.toByte(), (i shr 8).toByte(), 4), 0, 3)
                3 -> store.frame(i * 100L, 0, 0x200, byteArrayOf(i.toByte(), 1, 2, 3, 4, 5, 6, 7), 0, if (i % 7 == 0) 4 else 8)
                else -> if (i % 15 == 4) store.frame(i * 100L, 2, 0x300, byteArrayOf((i shr 4).toByte()), 0, 1)
            }
        }
        val messages = store.messages.toList()
        fun same(loaded: Map<Int, FrameStore.Payloads>, of: List<FrameStore.Message>) {
            for (message in of) {
                val each = store.payloads(message)
                val together = loaded.getValue(message.index)
                assertEquals(each.size, together.size)
                assertEquals(each.length, together.length)
                assertArrayEquals(each.times.copyOf(each.size), together.times.copyOf(together.size))
                assertArrayEquals(each.data.copyOf(each.size * each.length), together.data.copyOf(together.size * together.length))
            }
        }
        same(Analysis.payloads(store, messages), messages)
        val groups = messages.groupBy { it.id }.values.toList()
        assertEquals(1, Analysis.batches(store, groups).size)
        // a tiny budget: each id by itself, its two buses together
        val small = Analysis.batches(store, groups, budget = 1)
        assertEquals(groups, small.map { it.single() })
        for (batch in small) same(Analysis.payloads(store, batch.flatten()), batch.flatten())
        // a limit keeps each message's first frames
        val limited = Analysis.payloads(store, messages, limit = 5)
        for (message in messages) {
            val each = store.payloads(message)
            val first = limited.getValue(message.index)
            assertEquals(minOf(5, each.size), first.size)
            assertArrayEquals(each.times.copyOf(first.size), first.times.copyOf(first.size))
        }
    }

    @Test fun onlyTrueIsoTpIsSkippedAsDiagnostic() {
        // 0x7E0 whose first byte runs 0x08..0x0F: a "single frame" too long for 8 bytes, so a field, not ISO-TP
        val store = FrameStore()
        for (i in 0 until 2000) store.frame(i * 10_000L, 0, 0x7E0, byteArrayOf((8 + i / 50 % 8).toByte(), 0, 0, 0, 0, 0, 0, 0), 0, 8)
        // 0x7E8 answering in ISO-TP: single frames "03 41 0D xx"
        for (i in 0 until 2000) store.frame(i * 10_000L + 5_000, 0, 0x7E8, byteArrayOf(3, 0x41, 0x0D, (i / 20).toByte(), 0, 0, 0, 0), 0, 8)
        val found = AutoDecode.run(store, { null }, emptyList())
        assertTrue("the field in 7E0 is decoded", found.any { it.message.id == 0x7E0 })
        assertTrue("7E8 is diagnostic traffic", found.none { it.message.id == 0x7E8 })
    }

    @Test fun aByteRepeatedIsNoChecksum() {
        val store = FrameStore()
        for (i in 0 until 2000) { val v = (i / 7).toByte(); store.frame(i * 10_000L, 0, 0x321, byteArrayOf(v, v), 0, 2) }
        assertTrue(AutoDecode.run(store, { null }, emptyList()).none { it.signal.name.startsWith("CHECKSUM_") })
    }

    @Test fun aWarningMatrixOfZerosIsNoChecksum() {
        // 0x4D1: all zeros but bit 28, on in 15 of 2135 frames; byte 3 = 0 = the sum and XOR of the others matches by accident
        val store = FrameStore()
        for (i in 0 until 2135) store.frame(i * 1_000_000L, 3, 0x4D1, byteArrayOf(0, 0, 0, if (i in 1000 until 1015) 0x10 else 0, 0, 0, 0, 0), 0, 8)
        assertTrue(AutoDecode.run(store, { null }, emptyList()).none { it.signal.name.startsWith("CHECKSUM_") })
    }

    @Test fun aQuietMessagesTeslaChecksumIsStillFound() {
        // only a counter moves; byte 7 is its Tesla checksum, so it takes 16 values
        val id = 0x4D1
        val store = FrameStore()
        for (i in 0 until 2135) store.frame(i * 1_000_000L, 3, id, byteArrayOf((i and 15).toByte(), 0, 0, 0, 0, 0, 0, ((i and 15) + (id and 0xFF) + (id ushr 8)).toByte()), 0, 8)
        val found = AutoDecode.run(store, { null }, emptyList()).single { it.signal.name.startsWith("CHECKSUM_") }
        assertEquals("CHECKSUM_56", found.signal.name)
        assertTrue(found.evidence, "Tesla's" in found.evidence)
    }

    @Test fun overlappingMarkerWindowsEachCountTheirFlips() {
        val store = FrameStore()
        store.frame(0, 0, 0x100, byteArrayOf(0), 0, 1)
        store.frame(1_500, 0, 0x100, byteArrayOf(1), 0, 1)   // tick 15: inside both windows below
        val (total, windows) = store.windowFlips(intArrayOf(0, 10), 30)
        assertEquals(1, total[0]!![0])
        assertEquals(1, windows[0]!![0]!![0])
        assertEquals(1, windows[0]!![1]!![0])
    }

    @Test fun variableDlcCountsRemovedAndAddedBytesAsFlips() {
        val store = FrameStore()
        store.frame(0, 0, 0x100, byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7), 0, 8)
        store.frame(1_000, 0, 0x100, byteArrayOf(0), 0, 1)
        val (total, windows) = store.windowFlips(intArrayOf(0), 20)
        assertEquals(1, total[0]!![8])
        assertEquals(1, windows[0]!![0]!![8])
    }

    @Test fun renamedFieldsKeepTheirSignAndValueNames() {
        val signal = Signal("STATE_8", 8, 4, true, true, 1.0, 0.0, "", -1, false).also { it.valueNames = mapOf(15L to "SNA") }
        val renamed = signal.renamed("E1_STATE_8")
        assertTrue(renamed.signed)
        assertEquals(mapOf(15L to "SNA"), renamed.valueNames)
        assertEquals("E1_STATE_8", renamed.name)
    }

    @Test fun signalLinesTheAppCantReadSurviveARewrite() {
        val text = "BO_ 256 A: 8 X\n SG_\tTabbed : 0|8@1+ (1,0) [0|0] \"\" X\n SG_ Odd : weird stuff\n\nBO_ 512 B: 1 X\n SG_ b : 0|8@1+ (1,0) [0|0] \"\" X\n"
        val dbc = Dbc.parse(text, "t")
        assertEquals(listOf("Tabbed"), dbc.messages[256]!!.signals.map { it.name })
        assertEquals(listOf("b"), dbc.messages[512]!!.signals.map { it.name })
        val written = dbc.withSignal(256, "A", 8, Signal("New", 8, 8, true, false, 1.0, 0.0, "", -1, false)).write()
        assertTrue(written.contains(" SG_ Odd : weird stuff"))
        assertEquals(listOf("Tabbed", "New"), Dbc.parse(written, "t").messages[256]!!.signals.map { it.name })
    }

    @Test fun signalRangesAreReadAndWrittenBack() {
        val text = "VERSION \"\"\n\nBO_ 256 A: 8 XXX\n SG_ Speed : 0|16@1+ (0.1,0) [0|500] \"kph\" XXX\n SG_ Flag : 16|1@1+ (1,0) [0|0] \"\" XXX\n\n"
        val dbc = Dbc.parse(text, "t")
        val (speed, flag) = dbc.messages[256]!!.signals
        assertEquals(0.0, speed.min!!, 0.0)
        assertEquals(500.0, speed.max!!, 0.0)
        assertNull(flag.min)
        assertNull(flag.max)
        assertEquals(text, dbc.write())
        // a changed message is written anew, ranges included
        val written = dbc.withSignal(256, "A", 8, Signal("New", 24, 8, true, false, 1.0, 0.0, "", -1, false, -40.5, 215.0)).write()
        assertEquals(text.trimEnd('\n') + "\n SG_ New : 24|8@1+ (1,0) [-40.5|215] \"\" XXX\n\n", written)
        assertEquals(listOf(0.0 to 500.0, null to null, -40.5 to 215.0), Dbc.parse(written, "t").messages[256]!!.signals.map { it.min to it.max })
    }

    @Test fun renameAndLayoutKeepTheRange() {
        val dbc = Dbc.parse("BO_ 256 A: 8 XXX\n SG_ Speed : 0|16@1+ (0.1,0) [-10|500] \"kph\" XXX\n", "t")
        val speed = dbc.messages[256]!!.signals.single()
        val renamed = speed.renamed("VehicleSpeed")
        assertEquals(-10.0 to 500.0, renamed.min to renamed.max)
        val moved = SignalLayout.apply(speed, mapOf("start" to "8", "length" to "12"), 8)
        assertEquals(-10.0 to 500.0, moved.min to moved.max)
        val rewritten = dbc.withSignal(256, "A", 8, moved).write()
        assertTrue(rewritten.contains(" SG_ Speed : 8|12@1+ (0.1,0) [-10|500] \"kph\" XXX"))
    }

    @Test fun suggestionCopyKeepsMessageNameAndTime() {
        val store = FrameStore()
        store.frame(0, 0, 0x100, byteArrayOf(1), 0, 1)
        val s = Suggestion(store.messages[0], Signal("A", 0, 8, true, false, 1.0, 0.0, "", -1, false), "seen", 0.9, "MSG", 42)
        val renamed = s.copy(s.signal.renamed("B"), confidence = 0.8)
        assertEquals(listOf("B", "seen", "MSG"), listOf(renamed.signal.name, renamed.evidence, renamed.messageName))
        assertEquals(42, renamed.at)
        val capped = s.sameNameCapped().sameNameCapped()
        assertEquals(Fill.THIN, capped.confidence, 0.0)
        assertEquals("seen · ${Suggestion.SAME_NAME}", capped.evidence)
    }

    @Test fun sentFramesKnowTheirCarBus() {
        val store = FrameStore()
        store.frame(0, 1, 0x100, byteArrayOf(1), 0, 1)
        store.frame(0, 129, 0x100, byteArrayOf(1), 0, 1)
        val (heard, sent) = store.messages.sortedBy { it.bus }
        assertEquals(false to 1, heard.sent to heard.carBus)
        assertEquals(true to 1, sent.sent to sent.carBus)
    }

    @Test fun aRenamedMessageKeepsItsUnreadLinesAndTransmitter() {
        val text = "BO_ 256 A: 8 GTW\n SG_ Speed : 0|16@1+ (0.1,0) [0|500] \"kph\" XXX\n SG_ Odd ? garbage\n"
        val dbc = Dbc.parse(text, "t").withMessageName(256, "B", 8)
        val m = dbc.messages[256]!!
        assertEquals(listOf("B", "GTW"), listOf(m.name, m.transmitter))
        assertTrue(dbc.write().contains(" SG_ Odd ? garbage"))
        assertEquals(listOf("Speed"), dbc.withoutSignal(256, "Nope").messages[256]!!.signals.map { it.name })
    }

    @Test fun garbageAndCutRlogsReadWithoutCrashing() {
        val random = java.util.Random(7)
        for (size in listOf(0, 3, 8, 64, 4096)) {
            val bytes = ByteArray(size).also(random::nextBytes)
            runCatching { LogReader.read(bytes.inputStream(), { _, _, _, _, _, _ -> true }) }.exceptionOrNull()?.let { assertTrue("$size: $it", it is java.io.IOException) }
        }
    }

    @Test fun copiesOfALowerBusAreFound() {
        val store = FrameStore()
        for (i in 0 until 400) {
            val frame = byteArrayOf(i.toByte(), (i * 7).toByte())
            store.frame(i * 10_000L, 0, 0x100, frame, 0, 2)
            store.frame(i * 10_000L + 1, 2, 0x100, frame, 0, 2)                                // the party bus seen twice
            store.frame(i * 10_000L + 2, FrameStore.SENT_BUS, 0x100, frame, 0, 2)              // sent: never a copy
            store.frame(i * 10_000L + 3, 0, 0x200, byteArrayOf(i.toByte()), 0, 1)
            store.frame(i * 10_000L + 4, 1, 0x200, byteArrayOf((i + 1).toByte(), 1), 0, 2)    // another message with the id
        }
        // during a stream nothing is decided until the frames compared are there
        val early = HashMap<FrameStore.Message, Boolean>()
        val partial = FrameStore().apply { for (i in 0 until 10) { frame(i * 10L, 0, 0x100, byteArrayOf(1), 0, 1); frame(i * 10L + 1, 2, 0x100, byteArrayOf(1), 0, 1) } }
        assertFalse(AutoDecode.decideCopies(partial, early, whole = false))
        assertEquals(listOf(false), early.values.toList())                                       // bus 0 is never a copy
        val verdicts = HashMap<FrameStore.Message, Boolean>()
        assertTrue(AutoDecode.decideCopies(store, verdicts, whole = false))
        assertEquals(store.messages.size, verdicts.size)
        val copies = verdicts.filterValues { it }.keys
        assertEquals(listOf(2 to 0x100), copies.map { it.bus to it.id })
        // a log decides at once, the same way
        assertEquals(verdicts, HashMap<FrameStore.Message, Boolean>().also { AutoDecode.decideCopies(store, it, whole = true) })
        // the frames table's filter leaves them out, as a term of its own
        val hiding = Filter.hiding(null, copies, "copies hidden")!!
        assertEquals(listOf("copies hidden"), hiding.terms)
        for (m in store.messages) assertEquals(m !in copies, hiding.test(m, 0, m.data, 0, m.data.size, 0))
        assertNull(Filter.hiding(null, emptySet(), "copies hidden"))
    }

    @Test fun aBusThatWakesLaterIsComparedOverTheSameTime() {
        // bus 2 starts 10 s after bus 0 (1,000 frames in) and copies it from there: not among bus 0's first frames
        val store = FrameStore()
        for (i in 0 until 2_000) {
            val frame = byteArrayOf(i.toByte(), (i shr 8).toByte())
            store.frame(i * 10_000L, 0, 0x100, frame, 0, 2)
            if (i >= 1_000) store.frame(i * 10_000L + 300, 2, 0x100, frame, 0, 2)
        }
        for (whole in listOf(false, true)) {
            val verdicts = HashMap<FrameStore.Message, Boolean>()
            assertTrue(AutoDecode.decideCopies(store, verdicts, whole))
            assertEquals("whole=$whole", listOf(2), verdicts.filterValues { it }.keys.map { it.bus })
        }
        // Decode's way, with every frame loaded
        val group = store.messages.toList()
        val loaded = Analysis.payloads(store, group)
        assertEquals(listOf(false, true), group.sortedBy { it.bus }.map { AutoDecode.isCopy(it, group, loaded) })
        // the same frames at another time are no copy
        val shifted = FrameStore()
        for (i in 0 until 400) {
            val frame = byteArrayOf(i.toByte(), (i shr 8).toByte())
            shifted.frame(i * 10_000L, 0, 0x100, frame, 0, 2)
            shifted.frame(i * 10_000L + 100_000_000L, 2, 0x100, frame, 0, 2)
        }
        assertEquals(emptySet<FrameStore.Message>(), HashMap<FrameStore.Message, Boolean>().also { AutoDecode.decideCopies(shifted, it, whole = true) }.filterValues { it }.keys)
    }

    @Test fun aMergedRecordingIsNoCopyOfTheOpenOne() {
        // the open data's bus 0 and a merged log's bus 0 (10) saw the same frames; the merged log's bus 2 (12) copies its bus 0
        val store = FrameStore()
        for (i in 0 until 400) {
            val frame = byteArrayOf(i.toByte(), (i * 7).toByte())
            store.frame(i * 10_000L, 0, 0x100, frame, 0, 2)
            store.frame(i * 10_000L + 1, FrameStore.MERGED_BUS, 0x100, frame, 0, 2)
            store.frame(i * 10_000L + 2, FrameStore.MERGED_BUS + 2, 0x100, frame, 0, 2)
        }
        val verdicts = HashMap<FrameStore.Message, Boolean>().also { AutoDecode.decideCopies(store, it, whole = true) }
        assertEquals(listOf(FrameStore.MERGED_BUS + 2), verdicts.filterValues { it }.keys.map { it.bus })
        val group = store.messages.toList()
        val loaded = Analysis.payloads(store, group)
        assertEquals(listOf(false, false, true), group.sortedBy { it.bus }.map { AutoDecode.isCopy(it, group, loaded) })
        assertEquals(listOf(0, 1, 1), group.sortedBy { it.bus }.map { it.recording })
        // a sent frame belongs with the recording of the bus it went out on
        assertEquals(1, FrameStore.Message(FrameStore.SENT_BUS + FrameStore.MERGED_BUS + 1, 1, 0, 0).recording)
    }

    @Test fun payloadsCanBeReadOverASpan() {
        val store = FrameStore()
        for (i in 0 until 100) store.frame(i * 1_000L, 0, 0x100, byteArrayOf(i.toByte()), 0, 1)
        val m = store.messages[0]
        val p = Analysis.payloads(store, listOf(m), span = { 200..400 }).getValue(m.index)
        assertEquals((20..40).toList(), (0 until p.size).map { p.data[it].toInt() })
        assertEquals((20..40).map { it * 10 }, (0 until p.size).map { p.times[it] })
    }
}
