package com.ehoeve.canlens.core

/**
 * A change to one signal's bit layout, as the local API's `/layout` query asks for it.
 *
 * Give any of `start`, `length` (or `size`), `order` (or `endian` or `byteOrder`), `signed`, `factor` and `offset`.
 * A field that is left out stays as it is. `order` is `intel` (little-endian, start bit is the lowest) or `motorola`
 * (big-endian, start bit is the highest); `little`, `le` and `1`, and `big`, `be` and `0`, mean the same.
 * `signed` is `1`, `true`, `yes` or `signed`, or `0`, `false`, `no` or `unsigned`. `+` is unsigned and `-` is signed, as in a DBC (`@1+` / `@1-`).
 *
 * The result has to be a signal the DBC can hold: start bit 0..511, length 1..64, a finite factor other than 0, a
 * finite offset, and every bit inside a payload of [apply]'s `payloadBytes`. Anything else throws
 * [IllegalArgumentException] and returns no signal, so the caller does not write it.
 */
object SignalLayout {
    private val FIELD_KEYS = setOf("start", "size", "length", "order", "endian", "byteOrder", "signed", "factor", "offset")
    private val ORDER_KEYS = listOf("order", "endian", "byteOrder")
    private val maxBit = FrameStore.MAX_PAYLOAD * 8 - 1

    /**
     * [signal] with [fields] applied, fitting in [payloadBytes].
     * Keys other than the layout fields (the token, the signal key) are ignored.
     */
    fun apply(signal: Signal, fields: Map<String, String>, payloadBytes: Int): Signal {
        if (FIELD_KEYS.none { it in fields })
            throw IllegalArgumentException("give at least one of start, size or length, order, signed, factor, offset")
        val start = whole(fields, listOf("start"), "start: a bit number from 0 to $maxBit", 0..maxBit) ?: signal.start
        val size = whole(fields, listOf("size", "length"), "length: a whole number of bits from 1 to 64", 1..64, "size and length disagree") ?: signal.size
        val little = order(fields) ?: signal.littleEndian
        val signed = parseSigned(fields) ?: signal.signed
        val factor = number(fields, "factor") ?: signal.factor
        val offset = number(fields, "offset") ?: signal.offset
        if (!factor.isFinite() || factor == 0.0) throw IllegalArgumentException("factor: a finite number other than 0")
        if (!offset.isFinite()) throw IllegalArgumentException("offset: a finite number")
        val laid = signal.withLayout(start, size, little, signed, factor, offset)
        val inPayload = payloadBytes >= 1 && laid.fits(payloadBytes) && laid.bits.all { it in 0 until FrameStore.MAX_PAYLOAD * 8 }
        if (!inPayload) throw IllegalArgumentException("does not fit in this message's $payloadBytes-byte payload (start $start, $size bits, ${orderName(little)})")
        return laid
    }

    /** `start`, `length`, `order`, `signed`, `factor`, `offset`, as `/layout` and `/signals` report them. */
    fun describe(signal: Signal): List<Pair<String, Any>> = listOf(
        "start" to signal.start,
        "length" to signal.size,
        "order" to orderName(signal.littleEndian),
        "signed" to signal.signed,
        "factor" to signal.factor,
        "offset" to signal.offset,
    )

    private fun orderName(littleEndian: Boolean) = if (littleEndian) "intel" else "motorola"

    /** The one integer named by [keys], or null when none of them is present. Two names that differ are an error. */
    private fun whole(fields: Map<String, String>, keys: List<String>, invalid: String, range: IntRange, disagree: String = invalid): Int? {
        val present = keys.filter { it in fields }
        if (present.isEmpty()) return null
        val values = present.map { fields[it]!!.trim().toIntOrNull() ?: throw IllegalArgumentException(invalid) }
        if (values.distinct().size > 1) throw IllegalArgumentException(disagree)
        if (values.first() !in range) throw IllegalArgumentException(invalid)
        return values.first()
    }

    /** Intel (little-endian) or Motorola (big-endian), or null when no order field is present. */
    private fun order(fields: Map<String, String>): Boolean? {
        val present = ORDER_KEYS.filter { it in fields }
        if (present.isEmpty()) return null
        val values = present.map { littleEndian(fields[it]!!) ?: throw IllegalArgumentException("order: intel (little-endian) or motorola (big-endian)") }
        if (values.distinct().size > 1) throw IllegalArgumentException("order, endian and byteOrder disagree")
        return values.first()
    }

    private fun littleEndian(text: String): Boolean? = when (text.trim().lowercase().replace("-", "").replace("_", "").replace(" ", "")) {
        "intel", "little", "le", "1", "littleendian" -> true
        "motorola", "big", "be", "0", "bigendian" -> false
        else -> null
    }

    /** Signed or unsigned, or null when `signed` is absent. `+` and `-` are the DBC's own marks: `@1+` unsigned, `@1-` signed. */
    private fun parseSigned(fields: Map<String, String>): Boolean? {
        val text = fields["signed"] ?: return null
        return when (text.trim().lowercase()) {
            "1", "true", "yes", "signed", "-" -> true
            "0", "false", "no", "unsigned", "+" -> false
            else -> throw IllegalArgumentException("signed: 1 or 0 (signed or unsigned)")
        }
    }

    /** A finite number, or null when [key] is absent. A decimal comma is a point. Zero is left for the caller to judge. */
    private fun number(fields: Map<String, String>, key: String): Double? {
        val text = fields[key] ?: return null
        return text.trim().replace(',', '.').toDoubleOrNull()
            ?: throw IllegalArgumentException(if (key == "factor") "factor: a finite number other than 0" else "offset: a finite number")
    }
}
