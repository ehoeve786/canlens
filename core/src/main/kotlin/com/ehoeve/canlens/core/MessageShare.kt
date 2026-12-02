package com.ehoeve.canlens.core

/** One message as text to paste into a chat or an issue: what it is, the frame at the cursor, and its signals as DBC lines. */
object MessageShare {
    /**
     * [signals] are written as a DBC message block (`BO_`, `SG_`, `VAL_`), so the layout can be pasted into a DBC as it is.
     * [frame] is the payload at [seconds] on the log's timeline; both may be null.
     */
    fun text(bus: Int, id: Int, name: String, frames: Long, rate: Double, signals: List<Signal>, frame: ByteArray?, seconds: Double?): String = buildString {
        val length = frame?.size ?: 8
        append(name).append(" · bus ").append(bus).append(" · 0x").append(hex(id)).append(" · ").append(length).append(" bytes · ")
            .append(frames).append(" frames · ").append("%.1f".format(java.util.Locale.US, rate)).append(" Hz\n")
        if (frame != null) {
            append("Frame")
            if (seconds != null) append(" at ").append("%.2f".format(java.util.Locale.US, seconds)).append(" s")
            append(": ").append(frame.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }).append('\n')
        }
        if (signals.isEmpty()) {
            append("No signals defined in the DBC.\n")
        } else {
            // the DBC writer does the lines and the value tables; its file header is left out
            val dbc = Dbc("share", mapOf(id to DbcMessage(id, name, length, signals)), head = "\n")
            append('\n').append(dbc.write().substringAfter("BO_ ").let { "BO_ $it" }.trimEnd()).append('\n')
        }
    }

    /** The id as the app shows it: three digits, or eight for an extended one. */
    fun hex(id: Int) = if (id in 0..0x7FF) "%03X".format(id) else "%08X".format(CanId.raw(id))
}
