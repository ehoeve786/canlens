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

    /**
     * Why [signal]'s changes in [p] are too thin to trust a name, or null: it changed only once, or every change
     * sits in the first or last edge of the log ([first] to [last], store ticks). Muxed signals count only their page.
     */
    fun thin(p: FrameStore.Payloads, signal: Signal, multiplexor: Signal?, first: Int, last: Int): String? {
        val ones = if (signal.size >= 64) -1L else (1L shl signal.size) - 1
        val page = multiplexor?.takeIf { signal.muxValue >= 0 }
        val changed = ArrayList<Int>()
        var previous = 0L
        var seen = 0
        for (k in 0 until p.size) {
            if (page != null && page.raw(p.data, k * p.length) != signal.muxValue.toLong()) continue
            val raw = signal.raw(p.data, k * p.length) and ones
            if (seen++ > 0 && raw != previous) changed += p.times[k]
            previous = raw
        }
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

    /**
     * Names that share a stem once trailing digits are dropped: "powerDownMode12" and "powerDownMode15", and the
     * unsuffixed stem if it is in [names] too. A name that is the only one with its stem is left out.
     */
    fun sharedStem(names: Collection<String>): Set<String> {
        val groups = names.groupBy { it.replace(Regex("\\d+$"), "") }
        return groups.filter { (stem, group) -> stem.isNotEmpty() && group.size > 1 }.values.flatten().toHashSet()
    }
}
