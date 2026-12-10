package com.ehoeve.canlens.core

/** Checks the fields a model proposes for a message's uncovered bits ("Fill in the bits"). */
object Fill {
    /** A fit on fewer frames of its page, or fewer flips of its bits, rests on too little: its confidence is at most [LOW]. */
    const val FEW_FRAMES = 50
    const val FEW_FLIPS = 6
    const val LOW = 0.3
    /**
     * A name that changed only once, or only at the start or end of the log, is at most [THIN]: below the 0.7
     * threshold that ticks a suggestion. The edge is the first or last [EDGE_FRACTION] of the log, capped at [EDGE_SECONDS].
     */
    const val THIN = 0.4
    const val EDGE_FRACTION = 0.05
    const val EDGE_SECONDS = 30.0
    /** A burst (a shutdown, a wake-up): at least [BURST_FIELDS] fields whose every change lies in one [BURST_SECONDS] window. */
    const val BURST_SECONDS = 1.0
    const val BURST_FIELDS = 5
    /** How many values an enum takes ([Steps]); a named one without value names is at most [THIN]. */
    val ENUM_VALUES = 3..16
    const val UNNAMED_ENUM = "enum without value names"

    /** Whether [a] and [b] share a bit on a page both are present on (an unpaged field is on every page). */
    fun clash(a: Signal, b: Signal) = (a.muxValue < 0 || b.muxValue < 0 || a.muxValue == b.muxValue) && a.bits.any { it in b.bits }

    /**
     * Whether [signal] lies wholly in a [length]-byte payload (1 to 64 bits, either byte order) and clashes with none of [placed].
     * A paged one needs a multiplexor among [placed] that fits the payload and can take its page value.
     */
    fun fits(signal: Signal, length: Int, placed: List<Signal>): Boolean {
        if (signal.start !in 0 until length * 8 || signal.size !in 1..64 || !signal.fits(length)) return false
        if (signal.muxValue >= 0) {
            val mux = placed.firstOrNull { it.isMultiplexor } ?: return false
            if (!mux.fits(length) || mux.size < 31 && signal.muxValue >= 1 shl mux.size) return false
        }
        return placed.none { clash(it, signal) }
    }

    /** A DBC name unique among [taken]: [name], else [name] with [start] added, else null. */
    fun unique(name: String, start: Int, taken: Set<String>) = if (name !in taken) name else (name + start).takeIf { it !in taken }

    /** A value label safe in a VAL_ line: no quotes or control characters (they would end it), 40 characters at most. */
    fun label(text: String) = text.replace(Regex("[\"\\p{Cntrl}]"), "").trim().take(40)

    /**
     * Whether [signal] rests on few frames of its page or few flips of its bits in [p], counted between frames of that page.
     * [multiplexor] is the message's, which [fits] has checked for a paged [signal]; [signal] fits the payload.
     */
    fun few(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?): Boolean {
        val mask = if (signal.size == 64) -1L else (1L shl signal.size) - 1
        val page = multiplexor?.takeIf { signal.muxValue >= 0 }
        var frames = 0
        var flips = 0
        var last = 0L
        for (k in 0 until p.size) {
            if (page != null && page.raw(p.data, k * p.length) != signal.muxValue.toLong()) continue
            val raw = signal.raw(p.data, k * p.length) and mask
            if (frames++ > 0) flips += java.lang.Long.bitCount(raw xor last)
            last = raw
            if (frames >= FEW_FRAMES && flips >= FEW_FLIPS) return false
        }
        return true
    }

    /** The model's [claimed] confidence in 0..1 (0.5 when it gave none that is finite), at most [LOW] when it rests on [few]. */
    fun confidence(claimed: Double, few: Boolean) = confidence(claimed, if (few) LOW else 1.0)

    /** The model's [claimed] confidence in 0..1 (0.5 when it gave none that is finite), at most [cap]. */
    fun confidence(claimed: Double, cap: Double) = minOf(if (claimed.isFinite()) claimed.coerceIn(0.0, 1.0) else 0.5, cap)

    /** Each frame of [signal]'s page in [p] (all frames when unpaged): its index and [signal]'s raw value, masked to its size. */
    private inline fun eachValue(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?, action: (Int, Long) -> Unit) {
        val ones = if (signal.size >= 64) -1L else (1L shl signal.size) - 1
        val page = multiplexor?.takeIf { signal.muxValue >= 0 }
        for (k in 0 until p.size) {
            if (page != null && page.raw(p.data, k * p.length) != signal.muxValue.toLong()) continue
            action(k, signal.raw(p.data, k * p.length) and ones)
        }
    }

    /** The store times at which [signal]'s value in [p] changed. Muxed signals count only their page. */
    private fun changeTimes(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?): List<Int> {
        val changed = ArrayList<Int>()
        var previous = 0L
        var seen = false
        eachValue(p, signal, multiplexor) { k, raw ->
            if (seen && raw != previous) changed += p.times[k]
            previous = raw
            seen = true
        }
        return changed
    }

    /**
     * Why [signal]'s changes in [p] are too thin to trust a name, or null: it changed only once, or every change
     * sits in the first or last edge of the log ([first] to [last], store ticks). Muxed signals count only their page.
     */
    fun thin(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?, first: Int, last: Int): String? {
        val changed = changeTimes(p, signal, multiplexor)
        if (changed.isEmpty()) return null
        val once = changed.size == 1
        val span = last.toLong() - first
        val window = minOf((EDGE_SECONDS * FrameStore.TICKS_PER_SECOND).toLong(), (span * EDGE_FRACTION).toLong())
        val where = if (span > 2 * window && window > 0) when {
            changed.all { it.toLong() >= last.toLong() - window } -> "only at end of log"
            changed.all { it.toLong() <= first.toLong() + window } -> "only at start of log"
            else -> null
        } else null
        return when {
            once && where != null -> "changed only once, $where"
            once -> "changed only once"
            else -> where
        }
    }

    /** A field all of whose changes lie in one [BURST_SECONDS] window with those of [others] other such fields, from [at] (store ticks). */
    class Burst(val others: Int, val at: Int) {
        /** The evidence note; [first] is the store's first time. */
        fun note(first: Int) = "changed only in a burst with $others others at %.1f s".format((at.toLong() - first) / FrameStore.TICKS_PER_SECOND)
    }

    /** The first and last change of [signal] in [p] (store ticks), or null when it never changed. Muxed signals count only their page. */
    fun changeSpan(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?): IntArray? {
        var span: IntArray? = null
        var previous = 0L
        var seen = false
        eachValue(p, signal, multiplexor) { k, raw ->
            if (seen && raw != previous) { val t = p.times[k]; val s = span; if (s == null) span = intArrayOf(t, t) else s[1] = t }
            previous = raw
            seen = true
        }
        return span
    }

    /**
     * For each field's [changeSpan] (null: it never changed), its [Burst] or null: a shutdown or wake-up, where many
     * fields flip once together, says little about what each one means. A field is in one when every change it made
     * lies in a [BURST_SECONDS] window that holds every change of at least [BURST_FIELDS] fields in all.
     */
    fun bursts(spans: List<IntArray?>): List<Burst?> {
        val window = (BURST_SECONDS * FrameStore.TICKS_PER_SECOND).toLong()
        val inside = spans.indices.filter { i -> spans[i]?.let { it[1].toLong() - it[0] <= window } == true }.sortedBy { spans[it]!![0] }
        val firsts = LongArray(inside.size) { spans[inside[it]]!![0].toLong() }
        val lasts = LongArray(inside.size) { spans[inside[it]]!![1].toLong() }
        fun from(time: Long) = firsts.indexOfFirst { it >= time }.let { if (it < 0) firsts.size else it }
        // how many fields lie wholly in the window that starts at field a's first change
        val count = IntArray(inside.size) { a ->
            var n = 0
            var b = from(firsts[a])
            while (b < firsts.size && firsts[b] <= firsts[a] + window) { if (lasts[b] <= firsts[a] + window) n++; b++ }
            n
        }
        val result = arrayOfNulls<Burst>(spans.size)
        for (x in inside.indices) {
            // the windows that hold field x start at a first change between its last change less a window and its first
            var best = -1
            var a = from(lasts[x] - window)
            while (a < firsts.size && firsts[a] <= firsts[x]) { if (best < 0 || count[a] > count[best]) best = a; a++ }
            if (best >= 0 && count[best] >= BURST_FIELDS) result[inside[x]] = Burst(count[best] - 1, firsts[best].toInt())
        }
        return result.asList()
    }

    /** [changeSpan] of each of [fields] (message, signal, its message's multiplexor) in [store], their frames read a batch of messages at a time. */
    fun changeSpans(store: FrameStore, fields: List<Triple<FrameStore.Message, Signal, Signal?>>): List<IntArray?> {
        val spans = arrayOfNulls<IntArray>(fields.size)
        val byMessage = fields.indices.groupBy { fields[it].first }
        for (batch in Analysis.batches(store, byMessage.keys.map { listOf(it) })) {
            val loaded = Analysis.payloads(store, batch.flatten())
            for (message in batch.flatten()) {
                val p = loaded[message.index] ?: continue
                for (i in byMessage.getValue(message)) {
                    val (_, signal, mux) = fields[i]
                    if (signal.fits(p.length) && (mux == null || mux.fits(p.length))) spans[i] = changeSpan(p, signal, mux)
                }
            }
        }
        return spans.asList()
    }

    /**
     * Why a name of [signal] is at most [THIN], from its frames [p]: [thin], and an enum ([enumLike]) without value names.
     * [first] and [last] are the store's first and last times.
     */
    fun caveats(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?, first: Int, last: Int): List<String> =
        listOfNotNull(thin(p, signal, multiplexor, first, last), UNNAMED_ENUM.takeIf { signal.valueNames.isEmpty() && enumLike(p, signal, multiplexor) })

    /**
     * Steps of a field's raw values, one at a time ([add]): whether it is an enum, a field of [size] bits (2 to 32) that
     * takes 3 to 16 values and moves by jumps (at least a quarter of its changes skip a value), not by one step at a time
     * (a smooth number) or by the same step nearly always (a counter). Steps are counted around the field's range.
     */
    class Steps(private val size: Int) {
        private val mask = if (size >= 64) -1L else (1L shl size) - 1
        // at most one more than an enum takes: then it is none
        private val values = LongArray(ENUM_VALUES.last + 1)
        private var distinct = 0
        private val deltas = HashMap<Long, Int>()
        private var last = 0L
        private var seen = false
        private var changes = 0
        private var jumps = 0

        fun add(raw: Long) {
            val v = raw and mask
            if (distinct <= ENUM_VALUES.last && !has(v)) values[distinct++] = v
            if (seen && v != last && distinct <= ENUM_VALUES.last) {
                changes++
                val up = (v - last) and mask
                deltas.merge(up, 1, Int::plus)
                if (minOf(up, mask + 1 - up) >= 2) jumps++
            }
            last = v
            seen = true
        }

        private fun has(v: Long): Boolean { for (i in 0 until distinct) if (values[i] == v) return true; return false }

        val enum: Boolean get() = size in 2..32 && distinct in ENUM_VALUES && changes >= 2 && jumps * 4 >= changes &&
            (deltas.values.maxOrNull() ?: 0) * 10 < changes * 9
        val count: Int get() = distinct
    }

    /** Whether [signal] is an enum in [p] ([Steps]). Muxed signals count only their page. */
    fun enumLike(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?): Boolean {
        if (signal.size !in 2..32) return false
        val steps = Steps(signal.size)
        eachValue(p, signal, multiplexor) { _, raw -> steps.add(raw) }
        return steps.enum
    }

    /**
     * Names that share a stem once trailing digits are dropped: "powerDownMode12" and "powerDownMode15", and the
     * unsuffixed stem if it is in [names] too. A name that is the only one with its stem is left out.
     */
    fun sharedStem(names: Collection<String>): Set<String> {
        val groups = names.groupBy { it.replace(Regex("\\d+$"), "") }
        return groups.filter { (stem, group) -> stem.isNotEmpty() && group.size > 1 }.values.flatten().toHashSet()
    }
}
