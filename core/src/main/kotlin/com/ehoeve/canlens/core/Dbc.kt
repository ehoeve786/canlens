package com.ehoeve.canlens.core

class Signal(
    val name: String,
    /** DBC start bit: the least significant bit for little-endian, the most significant for big-endian. */
    val start: Int,
    val size: Int,
    val littleEndian: Boolean,
    val signed: Boolean,
    val factor: Double,
    val offset: Double,
    val unit: String,
    /** Value of the message's multiplexor this signal is present for, or -1 when always present. */
    val muxValue: Int,
    val isMultiplexor: Boolean,
    /** The DBC's `[min|max]` of the physical value; both null when it gives none (absent, or `[0|0]`). */
    val min: Double? = null,
    val max: Double? = null,
) {
    var valueNames: Map<Long, String> = emptyMap()

    private val lastByte = if (littleEndian) (start + size - 1) / 8 else start / 8 + (size - (start % 8 + 1) + 7).coerceAtLeast(0) / 8

    /** This signal with the given fields changed; everything else, the range and value names included, carries over. */
    fun copy(
        name: String = this.name, start: Int = this.start, size: Int = this.size, littleEndian: Boolean = this.littleEndian,
        signed: Boolean = this.signed, factor: Double = this.factor, offset: Double = this.offset, unit: String = this.unit,
        muxValue: Int = this.muxValue, isMultiplexor: Boolean = this.isMultiplexor,
    ) = Signal(name, start, size, littleEndian, signed, factor, offset, unit, muxValue, isMultiplexor, min, max).also { it.valueNames = valueNames }

    /** The same field under another name. */
    fun renamed(name: String) = copy(name = name)

    /** The same signal with a new bit layout. */
    fun withLayout(start: Int, size: Int, littleEndian: Boolean, signed: Boolean, factor: Double, offset: Double) =
        copy(start = start, size = size, littleEndian = littleEndian, signed = signed, factor = factor, offset = offset)

    /** Whether a payload of [length] bytes holds the whole signal. */
    fun fits(length: Int) = lastByte < length

    /** Raw value from the payload starting at [offset] in [data]; the caller has checked [fits]. */
    fun raw(data: ByteArray, offset: Int = 0): Long {
        var value = 0L
        if (littleEndian) {
            var bit = start
            var got = 0
            while (got < size) {
                val shift = bit and 7
                val n = minOf(8 - shift, size - got)
                value = value or (((data[offset + (bit ushr 3)].toLong() and 0xFF) ushr shift and ((1L shl n) - 1)) shl got)
                got += n
                bit += n
            }
        } else {
            var byte = offset + (start ushr 3)
            var high = start and 7
            var left = size
            while (left > 0) {
                val n = minOf(high + 1, left)
                value = (value shl n) or ((data[byte].toLong() and 0xFF) ushr (high + 1 - n) and ((1L shl n) - 1))
                left -= n
                byte++
                high = 7
            }
        }
        if (signed && size < 64 && value ushr (size - 1) and 1L == 1L) value -= 1L shl size
        return value
    }

    /** A 64-bit unsigned signal's raw value is the Long's bits read as unsigned. */
    fun physical(raw: Long) = (if (raw < 0 && !signed) raw.toULong().toDouble() else raw.toDouble()) * factor + offset

    /** The payload bits (byte * 8 + bit, bit 0 the least significant) this signal occupies, least significant first. */
    val bits: IntArray by lazy {
        IntArray(size).also { bits ->
            if (littleEndian) for (i in 0 until size) bits[i] = start + i
            else {
                var bit = start
                for (i in size - 1 downTo 0) { bits[i] = bit; bit = if (bit and 7 == 0) bit + 15 else bit - 1 }
            }
        }
    }
}

/**
 * [source] is the message's text in the file it was read from, written back as it was while the message is unchanged.
 * [unread]: its SG_ lines the app couldn't read, written back as they were when the message is changed. [transmitter]:
 * the node that sends it, as the file says.
 */
class DbcMessage(val id: Int, val name: String, val length: Int, val signals: List<Signal>, val source: String? = null, val unread: List<String> = emptyList(), val transmitter: String = NO_NODE) {
    /** The top-level multiplexor: with extended multiplexing a nested one (`m3M`) is a selector too, but not this one. */
    val multiplexor: Signal? = signals.firstOrNull { it.isMultiplexor && it.muxValue < 0 } ?: signals.firstOrNull { it.isMultiplexor }

    /** This message with the given fields changed, to be written anew ([source] dropped); its unread lines and transmitter stay. */
    fun changed(name: String = this.name, length: Int = this.length, signals: List<Signal> = this.signals) =
        DbcMessage(id, name, length, signals, unread = unread, transmitter = transmitter)

    /** The names of the [unread] signals. */
    val unreadNames: Set<String> get() = unread.mapNotNullTo(HashSet()) { UNREAD_NAME.find(it)?.groupValues?.get(1) }

    companion object {
        /** The node a DBC names when it names none. */
        const val NO_NODE = "XXX"
        private val UNREAD_NAME = Regex("""^\s*SG_\s+(\w+)""")
    }
}

/**
 * A DBC file. [head] is its text before the first message, [tail] the lines after the messages that are not signals:
 * comments, attributes, value names. Both are written back unchanged, so editing one message in the app keeps
 * everything else in the file as it was.
 */
class Dbc(val name: String, val messages: Map<Int, DbcMessage>, val head: String = "", val tail: List<String> = emptyList()) {

    /** A copy with [signal] added to message [id] (created as [messageName], [length] bytes, if new), replacing one of the same name. */
    fun withSignal(id: Int, messageName: String, length: Int, signal: Signal): Dbc {
        val old = messages[id]
        val signals = (old?.signals.orEmpty().filter { it.name != signal.name } + signal).sortedBy { it.bits.min() }
        val message = old?.changed(length = maxOf(old.length, length), signals = signals) ?: DbcMessage(id, messageName, length, signals)
        return Dbc(name, messages + (id to message), head, tail)
    }

    /** A copy with message [id] named [messageName]; a message it doesn't have yet is added, [length] bytes, without signals. */
    fun withMessageName(id: Int, messageName: String, length: Int): Dbc {
        val old = messages[id]
        return Dbc(name, messages + (id to (old?.changed(name = messageName) ?: DbcMessage(id, messageName, length, emptyList()))), head, tail)
    }

    fun withoutSignal(id: Int, signalName: String): Dbc {
        val old = messages[id] ?: return this
        return Dbc(name, messages + (id to old.changed(signals = old.signals.filter { it.name != signalName })), head, tail.filter { !isStatus(it, id, signalName) })
    }

    /**
     * How sure the decoding of each signal is (guess, plotted, confirmed), kept as a comment in the file so it goes
     * where the DBC goes: `CM_ SG_ <id> <signal> "CANLens: confirmed";` (older files say CanPilot). Keyed by id and signal name.
     */
    val statuses: Map<Pair<Int, String>, String> by lazy {
        tail.mapNotNull { line -> STATUS.find(line)?.let { m -> id(m.groupValues[1])?.let { (it to m.groupValues[2]) to m.groupValues[3] } } }.toMap()
    }

    /** A copy with the status of signal [signalName] of message [id] set, or cleared when [status] is null. */
    fun withStatus(id: Int, signalName: String, status: String?): Dbc =
        Dbc(name, messages, head, tail.filter { !isStatus(it, id, signalName) } + listOfNotNull(status?.let { "CM_ SG_ ${dbcId(id)} $signalName \"CANLens: $it\";" }))

    private fun isStatus(line: String, id: Int, signalName: String) = line.startsWith("CM_ SG_ ") && STATUS.find(line)?.let { id(it.groupValues[1]) == id && it.groupValues[2] == signalName } == true

    /**
     * DBC text: the file it was read from with only the changed messages written anew (their value names too; their
     * comments and attributes stay). Receivers of a changed message's signals are not kept.
     */
    fun write(): String = buildString {
        append(head.ifEmpty { "VERSION \"\"\n\nNS_ :\n\nBS_:\n\nBU_: XXX\n\n" })
        for (m in messages.values) {
            if (m.source != null) { append(m.source); continue }
            append("BO_ ").append(dbcId(m.id)).append(' ').append(m.name).append(": ").append(m.length).append(' ').append(m.transmitter).append('\n')
            for (s in m.signals) {
                append(" SG_ ").append(s.name).append(' ')
                if (s.muxValue >= 0) append('m').append(s.muxValue)
                if (s.isMultiplexor) append('M')
                if (s.muxValue >= 0 || s.isMultiplexor) append(' ')
                append(": ").append(s.start).append('|').append(s.size).append('@').append(if (s.littleEndian) '1' else '0').append(if (s.signed) '-' else '+')
                append(" (").append(number(s.factor)).append(',').append(number(s.offset)).append(") [").append(number(s.min ?: 0.0)).append('|').append(number(s.max ?: 0.0)).append("] \"").append(s.unit).append("\" XXX\n")
            }
            for (line in m.unread) append(line).append('\n')
            append('\n')
        }
        val changed = messages.values.filter { it.source == null }.associateBy { it.id }
        for (line in tail) {
            // a changed message's value names are written anew below, but for the signals the app couldn't read
            val values = if (line.startsWith("VAL_ ")) VALUES.find(line) else null
            val anew = values != null && id(values.groupValues[1])?.let { changed[it] }?.let { values.groupValues[2] !in it.unreadNames } == true
            if (!anew) append(line).append('\n')
        }
        for (m in changed.values) for (s in m.signals) if (s.valueNames.isNotEmpty()) {
            append("VAL_ ").append(dbcId(m.id)).append(' ').append(s.name)
            for ((value, label) in s.valueNames) append(' ').append(value).append(" \"").append(label).append('"')
            append(" ;\n")
        }
    }

    private fun number(v: Double) = if (v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()
    companion object {
        private val MESSAGE = Regex("""^BO_ (\d+) (\w+) *: *(\d+) *(\w+)?""")
        /** An SG_ line, also with a tab after SG_: it belongs to the message above it. */
        private val SIGNAL_LINE = Regex("""^\s*SG_\s""")
        private val SIGNAL = Regex("""^\s*SG_\s+(\w+) *(M|m\d+M?)? *: *(\d+)\|(\d+)@([01])([+-]) *\(([^,]+),([^)]+)\) *\[([^]|]*)\|?([^]]*)] *"([^"]*)"""")
        private val VALUES = Regex("""^VAL_ (\d+) (\w+) (.*)""")
        private val VALUE = Regex("""(-?\d+) "([^"]*)"""")
        private val STATUS = Regex("""^CM_ SG_ (\d+) (\w+) "(?:CanPilot|CANLens): (\w+)";""")

        /** An id as a DBC writes it: bit 31 set for an extended id. */
        private fun dbcId(id: Int) = if (CanId.isExtended(id)) CanId.raw(id).toLong() or 0x80000000L else id.toLong()

        /** Bits 29-31 of a DBC id are flags (bit 31: extended id); null for a number no id can be. */
        private fun id(text: String) = text.toLongOrNull()?.takeIf { it <= 0xFFFFFFFFL }?.let { CanId.of(it, it and 0x80000000L != 0L) }

        /** A value of a value table: a 64-bit unsigned one above Long's range as the same 64 bits, as [Signal.raw] reads them. */
        private fun value(text: String) = text.toLongOrNull() ?: text.toULongOrNull()?.toLong()

        fun parse(text: String, name: String): Dbc {
            val messages = LinkedHashMap<Int, DbcMessage>()
            val head = StringBuilder()
            val tail = ArrayList<String>()
            val block = StringBuilder()
            var id = 0
            var messageName = ""
            var length = 0
            var transmitter = DbcMessage.NO_NODE
            var signals: ArrayList<Signal>? = null
            // inside a quoted text (a comment) that goes on over more lines: its empty lines are its own
            var quoted = false
            val unread = ArrayList<String>()
            var seenMessage = false
            fun finish() {
                signals?.let { messages[id] = DbcMessage(id, messageName, length, it, block.append('\n').toString(), unread.toList(), transmitter) }
                signals = null
                unread.clear()
                block.setLength(0)
            }
            for (line in text.replace("\r\n", "\n").lineSequence()) {
                if (line.startsWith("BO_ ")) {
                    finish()
                    seenMessage = true
                    val m = MESSAGE.find(line) ?: continue
                    // a number too big for what it stands for makes the message one the app can't read, not the file
                    id = id(m.groupValues[1]) ?: continue
                    messageName = m.groupValues[2]; length = m.groupValues[3].toIntOrNull() ?: continue
                    transmitter = m.groupValues[4].ifEmpty { DbcMessage.NO_NODE }
                    signals = ArrayList()
                    block.append(line).append('\n')
                } else if (!seenMessage) {
                    head.append(line).append('\n')
                } else if (signals != null && SIGNAL_LINE.containsMatchIn(line)) {
                    block.append(line).append('\n')
                    val g = SIGNAL.find(line)?.groupValues
                    val mux = g?.get(2).orEmpty()
                    val start = g?.get(3)?.toIntOrNull()
                    val size = g?.get(4)?.toIntOrNull()
                    val muxValue = if (mux.startsWith("m")) mux.substring(1).trimEnd('M').toIntOrNull() else -1
                    if (g == null || start == null || size == null || muxValue == null) { unread += line; continue }
                    val min = g[9].trim().toDoubleOrNull()
                    val max = g[10].trim().toDoubleOrNull()
                    // [0|0] is the DBC way of saying "no range"
                    val ranged = min != null && max != null && (min != 0.0 || max != 0.0)
                    signals!! += Signal(
                        name = g[1], start = start, size = size.coerceIn(1, 64),
                        littleEndian = g[5] == "1", signed = g[6] == "-",
                        factor = g[7].trim().toDoubleOrNull() ?: 1.0, offset = g[8].trim().toDoubleOrNull() ?: 0.0, unit = g[11],
                        muxValue = muxValue,
                        isMultiplexor = mux.endsWith("M"),
                        min = min.takeIf { ranged }, max = max.takeIf { ranged },
                    )
                } else {
                    finish()
                    // empty lines between the parts go (the parts are written with their own); those inside a comment stay
                    if (line.isNotBlank() || quoted) tail += line
                    if (line.indices.count { line[it] == '"' && (it == 0 || line[it - 1] != '\\') } % 2 == 1) quoted = !quoted
                    val m = (if (line.startsWith("VAL_ ")) VALUES.find(line) else null) ?: continue
                    val signal = id(m.groupValues[1])?.let { messages[it] }?.signals?.firstOrNull { s -> s.name == m.groupValues[2] } ?: continue
                    signal.valueNames = VALUE.findAll(m.groupValues[3]).mapNotNull { v -> value(v.groupValues[1])?.let { it to v.groupValues[2] } }.toMap()
                }
            }
            finish()
            return Dbc(name, messages, head.toString(), tail)
        }
    }
}
