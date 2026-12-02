package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeslaLayoutTest {
    @Test fun bundledLayoutsMatchTheConfirmedBits() {
        val compressor = TeslaLayout.DBC.messages.getValue(0x2A7).signals.associateBy { it.name }
        check(compressor, "CMPD_speedRPM", 0, 11, false, 10.0, "RPM")
        check(compressor, "CMPD_speedDuty", 11, 10, false, 0.1, "%")
        check(compressor, "CMPD_inputHVPower", 21, 11, false, 10.0, "W")
        check(compressor, "CMPD_inputHVCurrent", 32, 9, false, 0.1, "A")
        check(compressor, "CMPD_inputHVVoltage", 41, 11, false, 0.5, "V")
        check(compressor, "CMPD_powerLimitActive", 55, 1, false, 1.0, "")
        check(compressor, "CMPD_state", 56, 4, false, 1.0, "")
        check(compressor, "CMPD_wasteHeatState", 60, 2, false, 1.0, "")
        check(compressor, "CMPD_powerLimitTooLowToStart", 62, 1, false, 1.0, "")
        check(compressor, "CMPD_ready", 63, 1, false, 1.0, "")
        assertEquals(10, compressor.size)
        assertTrue(compressor.values.none { 52 in it.bits || 53 in it.bits })
        assertFalse(compressor.containsKey("CMPD_25huntModeActive"))
        val power = TeslaLayout.DBC.messages.getValue(0x266).signals.single()
        assertEquals("RearPower266", power.name)
        assertEquals(41, power.start)
        assertEquals(11, power.size)
        assertTrue(power.littleEndian)
        assertTrue(power.signed)
        assertEquals(0.5, power.factor, 0.0)
        assertEquals(0.0, power.offset, 0.0)
        assertEquals("kW", power.unit)
        assertFalse(40 in power.bits)
        assertNull(TeslaLayout.DBC.messages[0x2A8])
        assertNull(TeslaLayout.DBC.messages[0x287])
        assertNull(TeslaLayout.DBC.messages[0x2E5])
    }

    @Test fun signalsDecodeTheConfirmedScaling() {
        val compressor = TeslaLayout.DBC.messages.getValue(0x2A7).signals.associateBy { it.name }
        val frame = ByteArray(8)
        poke(frame, 0, 11, 415)
        poke(frame, 11, 10, 380)
        poke(frame, 21, 11, 236)
        poke(frame, 32, 9, 50)
        poke(frame, 41, 11, 800)
        poke(frame, 56, 4, 1)
        poke(frame, 63, 1, 1)
        assertEquals(4150.0, read(compressor.getValue("CMPD_speedRPM"), frame), 1e-9)
        assertEquals(38.0, read(compressor.getValue("CMPD_speedDuty"), frame), 1e-9)
        assertEquals(2360.0, read(compressor.getValue("CMPD_inputHVPower"), frame), 1e-9)
        assertEquals(5.0, read(compressor.getValue("CMPD_inputHVCurrent"), frame), 1e-9)
        assertEquals(400.0, read(compressor.getValue("CMPD_inputHVVoltage"), frame), 1e-9)
        assertEquals(1.0, read(compressor.getValue("CMPD_state"), frame), 1e-9)
        assertEquals(1.0, read(compressor.getValue("CMPD_ready"), frame), 1e-9)
        val power = TeslaLayout.DBC.messages.getValue(0x266).signals.single()
        val live = ByteArray(8)
        poke(live, 40, 1, 1)
        poke(live, 41, 11, 20)
        assertEquals(10.0, read(power, live), 1e-9)
        val wide = Signal("wide", 40, 12, true, true, 0.25, 0.0, "kW", -1, false)
        assertEquals(10.25, read(wide, live), 1e-9)
        val neg = ByteArray(8)
        poke(neg, 41, 11, -2)
        assertEquals(-1.0, read(power, neg), 1e-9)
    }

    @Test fun correctionsReplaceTheStaleCommunitySignalsAndKeepTheHeatFields() {
        val store = store()
        val rear = message(store, 0x266)
        val old = message(store, 0x2A8)
        val cmpd = message(store, 0x2A7)
        val community = listOf(
            suggestion(old, "CMPD_speedRPM", 0, 11, false, 10.0, "RPM"),
            suggestion(old, "CMPD_ready", 63, 1, false, 1.0, ""),
            suggestion(old, "OTHER_flag", 52, 1, false, 1.0, ""),
            suggestion(cmpd, "CMPD_25huntModeActive", 52, 2, false, 1.0, ""),
            suggestion(rear, "RearPower266", 0, 11, true, 0.5, "kW"),
            suggestion(rear, "RearHeatPowerOptimal266", 16, 8, false, 0.08, "kW"),
            suggestion(rear, "RearHeatPowerMax266", 24, 8, false, 0.08, "kW"),
            suggestion(rear, "RearHeatPower266", 32, 8, false, 0.08, "kW"),
            suggestion(rear, "RearExcessHeatCmd", 40, 8, false, 0.08, "kW"),
            suggestion(rear, "RearPowerLimit266", 48, 9, false, 1.0, "kW"),
            suggestion(rear, "FIELD_16", 16, 32, false, 1.0, ""),
        )
        val found = AutoDecode.withTeslaLayout(store, { null }, community)
        val names = found.filter { it.message.id == 0x2A7 }.map { it.signal.name }
        assertEquals(10, names.size)
        assertTrue(names.containsAll(TeslaLayout.DBC.messages.getValue(0x2A7).signals.map { it.name }))
        assertTrue(found.filter { it.message.id == 0x2A7 }.all { it.confidence >= 0.7 && it.messageName == "CMPD_state" && it.evidence.startsWith("From CANLens") })
        assertTrue(found.none { it.signal.name == "CMPD_25huntModeActive" || (it.message.id == 0x2A7 && it.signal.start == 52 && it.signal.size == 2) })
        assertTrue(found.none { it.message.id == 0x2A8 && it.signal.name.startsWith("CMPD_") })
        assertEquals(listOf("OTHER_flag"), found.filter { it.message.id == 0x2A8 }.map { it.signal.name })
        val power = found.filter { it.message.id == 0x266 && it.signal.name == "RearPower266" }.single()
        assertEquals(41, power.signal.start)
        assertEquals(11, power.signal.size)
        assertTrue(power.signal.signed)
        assertEquals(0.5, power.signal.factor, 0.0)
        assertEquals("kW", power.signal.unit)
        assertFalse(power.overlaps)
        assertEquals(
            listOf("RearHeatPowerOptimal266", "RearHeatPowerMax266", "RearHeatPower266"),
            found.filter { it.message.id == 0x266 && it.signal.name.startsWith("RearHeat") }.map { it.signal.name },
        )
        assertTrue(found.none { it.message.id == 0x266 && (it.signal.name == "RearExcessHeatCmd" || it.signal.name == "RearPowerLimit266" || it.signal.name == "FIELD_16") })
        assertTrue(found.none { it.message.id == 0x266 && it.signal.start == 0 && it.signal.size == 11 })
        assertTrue(found.none { it.message.id == 0x287 || it.message.id == 0x2E5 })
    }

    @Test fun communityCheckDropsTheOldIdsOnceTheFramesAreThere() {
        val store = store()
        val community = Dbc.parse(
            """
            BO_ 680 ID2A8CMPD_state: 8 X
             SG_ CMPD_speedRPM : 0|11@1+ (10,0) [0|0] "RPM" X
             SG_ CMPD_ready : 63|1@1+ (1,0) [0|0] "" X
             SG_ OTHER_flag : 52|1@1+ (1,0) [0|0] "" X
            BO_ 614 ID266RearInverterPower: 8 X
             SG_ RearHeatPowerOptimal266 : 16|8@1+ (0.08,0) [0|0] "kW" X
             SG_ RearHeatPowerMax266 : 24|8@1+ (0.08,0) [0|0] "kW" X
             SG_ RearHeatPower266 : 32|8@1+ (0.08,0) [0|0] "kW" X
             SG_ RearExcessHeatCmd : 40|8@1+ (0.08,0) [0|0] "kW" X
             SG_ RearPowerLimit266 : 48|9@1+ (1,0) [0|0] "kW" X
             SG_ RearPower266 : 0|11@1- (0.5,0) [0|0] "kW" X
            """.trimIndent(),
            "model3dbc",
        )
        val listed = AutoDecode.fromCommunity(store, { null }, listOf("model3dbc" to community))
        assertTrue(listed.any { it.message.id == 0x2A8 && it.signal.name == "CMPD_speedRPM" })
        assertTrue(listed.any { it.message.id == 0x266 && it.signal.start == 0 })
        val found = AutoDecode.withTeslaLayout(store, { null }, listed)
        assertTrue(found.any { it.message.id == 0x2A7 && it.signal.name == "CMPD_inputHVPower" })
        assertTrue(found.none { it.message.id == 0x2A8 && it.signal.name.startsWith("CMPD_") })
        assertEquals(listOf("OTHER_flag"), found.filter { it.message.id == 0x2A8 }.map { it.signal.name })
        assertEquals(41, found.single { it.message.id == 0x266 && it.signal.name == "RearPower266" }.signal.start)
        assertEquals(3, found.count { it.message.id == 0x266 && it.signal.name.startsWith("RearHeat") })
        assertTrue(found.none { it.signal.name == "RearExcessHeatCmd" || it.signal.name == "RearPowerLimit266" })
    }

    @Test fun anOverlappingLoadedSignalDoesNotHideTheCorrection() {
        val store = store()
        val known = Dbc.parse(
            """
            BO_ 614 RearInverterPower: 8 X
             SG_ RearPower266 : 0|11@1- (0.5,0) [0|0] "kW" X
             SG_ RearHeatPower266 : 32|8@1+ (0.08,0) [0|0] "kW" X
             SG_ DIR_excessHeatCommand : 40|8@1+ (1,0) [0|0] "" X
             SG_ DIR_drivePowerMax : 48|9@1+ (1,0) [0|0] "kW" X
            """.trimIndent(),
            "loaded",
        )
        val found = AutoDecode.withTeslaLayout(store, { if (it.id == 0x266) known.messages[0x266] else null }, emptyList())
        val power = found.single { it.message.id == 0x266 }
        assertEquals(41, power.signal.start)
        assertTrue(power.overlaps)
        val saved = Dbc.parse("BO_ 614 RearInverterPower: 8 X\n SG_ RearPower266 : 41|11@1- (0.5,0) [0|0] \"kW\" X\n", "saved")
        assertTrue(AutoDecode.withTeslaLayout(store, { if (it.id == 0x266) saved.messages[0x266] else null }, emptyList()).none { it.message.id == 0x266 })
    }

    @Test fun aSignalAlreadySavedIsNotOfferedAgain() {
        val store = store()
        val partial = Dbc.parse("BO_ 679 CMPD_state: 8 X\n SG_ CMPD_speedRPM : 0|11@1+ (10,0) [0|0] \"RPM\" X\n", "part")
        val found = AutoDecode.withTeslaLayout(store, { if (it.id == 0x2A7) partial.messages[0x2A7] else null }, emptyList())
        assertTrue(found.none { it.signal.name == "CMPD_speedRPM" })
        assertEquals(9, found.count { it.message.id == 0x2A7 })
    }

    @Test fun theOldCompressorIdStaysWhen2A7IsAbsent() {
        val store = FrameStore()
        repeat(20) { i -> store.frame(i * 10_000L, 1, 0x2A8, byteArrayOf(10, 0, 0, 0, 0, 0, 0, 1), 0, 8) }
        val old = message(store, 0x2A8)
        val found = AutoDecode.withTeslaLayout(store, { null }, listOf(suggestion(old, "CMPD_speedRPM", 0, 11, false, 10.0, "RPM")))
        assertEquals(listOf("CMPD_speedRPM"), found.map { it.signal.name })
        assertTrue(found.none { it.message.id == 0x2A7 })
    }

    @Test fun aHigherBusCopyAndAShortFrameAreNotCorrected() {
        val store = FrameStore()
        val payload = ByteArray(8) { 1 }
        repeat(30) { i ->
            store.frame(i * 10_000L, 1, 0x2A7, payload, 0, 8)
            store.frame(i * 10_000L + 1, 2, 0x2A7, payload, 0, 8)
            store.frame(i * 10_000L + 2, 1, 0x266, byteArrayOf(1, 2, 3, 4), 0, 4)
        }
        val found = AutoDecode.withTeslaLayout(store, { null }, emptyList())
        assertTrue(found.any { it.message.id == 0x2A7 && it.message.bus == 1 })
        assertTrue(found.none { it.message.bus == 2 })
        assertTrue(found.none { it.message.id == 0x266 })
    }

    private fun check(signals: Map<String, Signal>, name: String, start: Int, size: Int, signed: Boolean, factor: Double, unit: String) {
        val signal = signals.getValue(name)
        assertEquals(start, signal.start)
        assertEquals(size, signal.size)
        assertTrue(signal.littleEndian)
        assertEquals(signed, signal.signed)
        assertEquals(factor, signal.factor, 0.0)
        assertEquals(0.0, signal.offset, 0.0)
        assertEquals(unit, signal.unit)
    }

    private fun read(signal: Signal, data: ByteArray) = signal.physical(signal.raw(data))

    private fun poke(data: ByteArray, start: Int, size: Int, value: Long) {
        var bit = start
        var left = size
        var rest = value and ((1L shl size) - 1)
        while (left > 0) {
            val shift = bit and 7
            val n = minOf(8 - shift, left)
            val mask = (1 shl n) - 1
            val index = bit ushr 3
            data[index] = (data[index].toInt() and (mask shl shift).inv() or ((rest and mask.toLong()).toInt() shl shift)).toByte()
            rest = rest ushr n
            left -= n
            bit += n
        }
    }

    /** 0x2A7, 0x2A8 and 0x266 on bus 1, plus the ids this must not invent a layout for. Bytes are non-zero so a community signal is not skipped for staying at 0. */
    private fun store(): FrameStore {
        val store = FrameStore()
        val cmpd = ByteArray(8)
        poke(cmpd, 0, 11, 415)
        poke(cmpd, 63, 1, 1)
        val old = ByteArray(8)
        poke(old, 0, 11, 10)
        poke(old, 52, 1, 1)
        poke(old, 63, 1, 1)
        val rear = ByteArray(8)
        poke(rear, 0, 11, 100)
        poke(rear, 16, 8, 1)
        poke(rear, 24, 8, 2)
        poke(rear, 32, 8, 3)
        poke(rear, 40, 8, 4)
        poke(rear, 48, 9, 10)
        repeat(30) { i ->
            val t = i * 10_000L
            store.frame(t, 1, 0x2A7, cmpd, 0, 8)
            store.frame(t + 1, 1, 0x2A8, old, 0, 8)
            store.frame(t + 2, 1, 0x266, rear, 0, 8)
            store.frame(t + 3, 1, 0x287, ByteArray(8) { 1 }, 0, 8)
            store.frame(t + 4, 1, 0x2E5, ByteArray(8) { 1 }, 0, 8)
        }
        return store
    }

    private fun message(store: FrameStore, id: Int) = store.messages.first { it.id == id }

    private fun suggestion(message: FrameStore.Message, name: String, start: Int, size: Int, signed: Boolean, factor: Double, unit: String) =
        Suggestion(message, Signal(name, start, size, true, signed, factor, 0.0, unit, -1, false), "From model3dbc ($name)", 0.75, "M")
}
