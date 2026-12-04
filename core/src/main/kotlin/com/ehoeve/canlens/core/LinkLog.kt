package com.ehoeve.canlens.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The last [capacity] steps of a link (the DashKit's Bluetooth), oldest first, each with its wall-clock time, so a phone
 * test can see why a connect stalled without logcat. Safe to add from any thread.
 */
class LinkLog(private val capacity: Int = 50) {
    data class Step(val millis: Long, val text: String)

    init { require(capacity > 0) { "capacity must be positive" } }

    private val steps = ArrayDeque<Step>(capacity)

    /** Every step added, including those since dropped, so a viewer can tell when to read again. */
    @Volatile var added = 0L; private set

    @Synchronized fun add(text: String, millis: Long = System.currentTimeMillis()) {
        if (steps.size == capacity) steps.removeFirst()
        steps.addLast(Step(millis, text))
        added++
    }

    @Synchronized fun steps(): List<Step> = steps.toList()

    /** One line per step, `HH:mm:ss.SSS text`, in [zone]. */
    fun lines(zone: ZoneId = ZoneId.systemDefault()): List<String> = steps().map { "${clock(it.millis, zone)} ${it.text}" }

    companion object {
        private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        /** [millis] since the epoch as `HH:mm:ss.SSS` in [zone]. */
        fun clock(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String = CLOCK.withZone(zone).format(Instant.ofEpochMilli(millis))
    }
}
