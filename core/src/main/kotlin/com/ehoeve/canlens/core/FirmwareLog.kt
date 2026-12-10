package com.ehoeve.canlens.core

/**
 * The DashKit firmware's own log lines about an update and its boot (the text after "G,", e.g.
 * `I (1234) fw_update: verified, next boot: ota_1`), read into what an install needs to know. Firmware from before
 * these lines says none of this; every reader returns null then.
 */
object FirmwareLog {
    sealed class Update {
        /** It erased [slot] and writes the image there. */
        data class Begin(val bytes: Long, val slot: String) : Update()
        /** All bytes are in; it verifies the image now. */
        data object Written : Update()
        /** The image checked out; it boots [slot] next. */
        data class Verified(val slot: String) : Update()
        /** It gave up after [got] bytes, for [why]. */
        data class Stopped(val got: Long, val why: String) : Update()
        /** About to restart; [answered]: its "O," line was queued. */
        data class Restarting(val answered: Boolean) : Update()
    }

    /**
     * The boot line: [reset] reason, the slot [running] and its [state] (`new`, `pending` or `valid`), the slot to
     * [boot] next, the slot that last failed ([lastInvalid], null for none), and its build ([build], as the "V" line).
     */
    data class Boot(val reset: Int, val running: String, val state: String, val boot: String, val lastInvalid: String?, val build: String) {
        /** A reset that means it crashed or hung: a panic or a watchdog. */
        val crashed: Boolean get() = reset in CRASH_RESETS
    }

    private val BEGIN = Regex("""fw_update: begin: (\d+) bytes into (\S+)""")
    private val VERIFIED = Regex("""fw_update: verified, next boot: (\S+)""")
    private val STOPPED = Regex("""fw_update: stopped at (\d+) of \d+ bytes: (.*)""")
    // fields before V are read by name, so one the firmware adds (reset name, prev_uptime=…) changes nothing; V is the
    // free-text tail, less the ", <n> ms ago" it has had since 2026-12-09 (an older ",<version>" stays). "boot: reset="
    // as a word, so "reboot:" or a field named like it is not taken for the line
    private val BOOT = Regex("""\bboot: (reset=.*?) V=(.*?)(?:, \d+ ms ago)?\s*$""")
    private val DIGITS = Regex("""\d+""")
    private val FIELD = Regex("""(\w+)=(\S+)""")
    private val RESET = Regex("""reset reason=(\d+)""")
    private val CRASH_RESETS = setOf(4, 5, 6, 7, 9)

    fun update(line: String): Update? {
        BEGIN.find(line)?.let { return Update.Begin(it.groupValues[1].toLong(), it.groupValues[2]) }
        if ("fw_update: all " in line && "bytes written, verifying" in line) return Update.Written
        VERIFIED.find(line)?.let { return Update.Verified(it.groupValues[1]) }
        STOPPED.find(line)?.let { return Update.Stopped(it.groupValues[1].toLong(), it.groupValues[2].trim()) }
        if ("USB update: done, restarting" in line) return Update.Restarting(!line.contains("answer not sent"))
        return null
    }

    fun boot(line: String): Boot? {
        val m = BOOT.find(line) ?: return null
        val f = FIELD.findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        // the number even when a name is stuck to it ("4(panic)")
        return Boot(f["reset"]?.let { DIGITS.find(it)?.value?.toIntOrNull() } ?: return null, f["running"] ?: return null, f["state"] ?: return null,
            f["boot"] ?: return null, f["last_invalid"]?.takeUnless { it == "none" }, m.groupValues[2].trim())
    }

    /** The reset reason of a "firmware starting" line, or null. */
    fun resetReason(line: String): Int? = if ("firmware starting" in line) RESET.find(line)?.groupValues?.get(1)?.toInt() else null

    /** It marked the running firmware valid: it stays on it. */
    fun confirmed(line: String): Boolean = "app confirmed valid" in line

    /** ESP-IDF's reset reasons, as said in a report. */
    fun resetName(reason: Int): String = when (reason) {
        1 -> "power on"
        3 -> "software restart"
        4 -> "crash (panic)"
        5, 6, 7 -> "watchdog"
        8 -> "deep sleep"
        9 -> "brownout"
        11 -> "USB host reset"
        else -> "reason $reason"
    }
}
