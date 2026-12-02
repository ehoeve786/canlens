package com.ehoeve.canlens.core

/**
 * Layouts the community Tesla DBCs still get wrong, for a 2023 Model Y RWD with a heat pump.
 * The downloaded files are left as they are. [AutoDecode.withTeslaLayout] offers these on top, as suggestions
 * the user adds to their own DBC.
 *
 * Compressor power moved from `0x2A8` to [CMPD] and kept the old `CMPD_state` layout. Bits 52–53 are not a signal
 * (`CMPD_25huntModeActive` is always 0). Rear motor power on [REAR_POWER] is bits 41–51, signed, 0.5 kW. Bit 40 is a
 * live flag. The community field at bits 0–10 reads garbage. Heat fields in bytes 2–4 of that message are not
 * replaced: what they mean on this firmware is unconfirmed.
 */
object TeslaLayout {
    const val SOURCE = "CANLens"
    /** Suggestions from here are at least this sure, so they start ticked. */
    const val CONFIDENCE = 0.85
    const val LENGTH = 8
    /** Compressor, vehicle bus. Was `0x2A8`. */
    const val CMPD = 0x2A7
    const val CMPD_OLD = 0x2A8
    /** Rear inverter power, vehicle bus. */
    const val REAR_POWER = 0x266

    val DBC: Dbc = Dbc.parse(
        """
        VERSION ""

        NS_ :

        BS_:

        BU_: XXX

        BO_ 679 CMPD_state: 8 VehicleBus
         SG_ CMPD_speedRPM : 0|11@1+ (10,0) [0|0] "RPM" XXX
         SG_ CMPD_speedDuty : 11|10@1+ (0.1,0) [0|0] "%" XXX
         SG_ CMPD_inputHVPower : 21|11@1+ (10,0) [0|0] "W" XXX
         SG_ CMPD_inputHVCurrent : 32|9@1+ (0.1,0) [0|0] "A" XXX
         SG_ CMPD_inputHVVoltage : 41|11@1+ (0.5,0) [0|0] "V" XXX
         SG_ CMPD_powerLimitActive : 55|1@1+ (1,0) [0|0] "" XXX
         SG_ CMPD_state : 56|4@1+ (1,0) [0|0] "" XXX
         SG_ CMPD_wasteHeatState : 60|2@1+ (1,0) [0|0] "" XXX
         SG_ CMPD_powerLimitTooLowToStart : 62|1@1+ (1,0) [0|0] "" XXX
         SG_ CMPD_ready : 63|1@1+ (1,0) [0|0] "" XXX

        BO_ 614 RearInverterPower: 8 VehicleBus
         SG_ RearPower266 : 41|11@1- (0.5,0) [0|0] "kW" XXX
        """.trimIndent(),
        SOURCE,
    )

    fun evidence(message: DbcMessage) = when (message.id) {
        CMPD -> "From CANLens (${message.name}) · community DBCs still have this layout on 2A8"
        REAR_POWER -> "From CANLens (${message.name}) · community bits 0-10 read garbage; bit 40 is a live flag, not part of the power"
        else -> "From CANLens (${message.name})"
    }

    /**
     * A community or guessed suggestion [TeslaLayout] replaces: the compressor layout on [CMPD_OLD] once [CMPD] is in
     * the log ([cmpdMoved]), the stale rear-power field at bits 0–10, and `CMPD_25huntModeActive` (bits 52–53).
     */
    fun hides(suggestion: Suggestion, cmpdMoved: Boolean): Boolean {
        val signal = suggestion.signal
        if (signal.name == "CMPD_25huntModeActive") return true
        if (suggestion.message.id == CMPD && signal.start == 52 && signal.size == 2) return true
        if (cmpdMoved && suggestion.message.id == CMPD_OLD && signal.name.startsWith("CMPD_")) return true
        return suggestion.message.id == REAR_POWER && suggestion.message.data.size == LENGTH &&
            signal.start == 0 && signal.size == 11 && signal.littleEndian && signal.signed && signal.factor == 0.5 && signal.offset == 0.0
    }
}
