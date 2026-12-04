package com.ehoeve.canlens.core

/**
 * How a live stream that gets no frames spends the battery: it tries again later each time, looks for its device on
 * the network at most once a minute, ends after [GIVE_UP_MS] without a frame, and runs the phone's sensors only while
 * the car's frames come.
 */
object Reconnect {
    /** The wait before each try again, by failures in a row; the last one repeats. */
    private val DELAYS_MS = longArrayOf(2_000, 5_000, 15_000, 30_000, 60_000)
    /** A network sweep for the device (the comma on the Wi-Fi or hotspot) at most this often. */
    const val SWEEP_EVERY_MS = 60_000L
    /** No frame for this long and the stream ends, its wake lock and service with it. */
    const val GIVE_UP_MS = 10 * 60_000L
    /** No car frame for this long and the phone's sensors (GPS among them) stop until the next frame. */
    const val SENSORS_IDLE_MS = 10_000L

    /** The wait after [failures] failed tries in a row (1 or more). */
    fun delayMs(failures: Int): Long = DELAYS_MS[(failures - 1).coerceIn(0, DELAYS_MS.lastIndex)]

    /** Whether a sweep may run now, [sinceSweepMs] after the last one (Long.MAX_VALUE when none ran). */
    fun maySweep(sinceSweepMs: Long): Boolean = sinceSweepMs >= SWEEP_EVERY_MS

    /** Whether a stream [sinceFrameMs] past its last frame (or its start, before the first) should end. */
    fun giveUp(sinceFrameMs: Long): Boolean = sinceFrameMs >= GIVE_UP_MS

    /** Whether the phone's sensors should stop, [sinceFrameMs] past the last car frame. */
    fun sensorsIdle(sinceFrameMs: Long): Boolean = sinceFrameMs >= SENSORS_IDLE_MS
}
