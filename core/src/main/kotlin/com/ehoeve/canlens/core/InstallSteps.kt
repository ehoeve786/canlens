package com.ehoeve.canlens.core

/**
 * How far an install of DashKit firmware through the comma got, step by step, each with its state, a detail line and
 * when it started and ended; the upload's bytes and rate. Fed from the install's own thread, read as [snapshot]s from
 * any thread. A step that fails ends the install there; the steps after it stay pending.
 */
class InstallSteps(private val clock: () -> Long = System::currentTimeMillis) {
    enum class Step(val title: String) {
        FIND("Finding the comma"),
        ACCEPT("Comma accepts the install"),
        UPLOAD("Uploading to the DashKit"),
        CHECK("DashKit checks the image"),
        RESTART("Restarting"),
        BUILD("New build reported"),
        RUNNING("New firmware running"),
        STAYS("Still up after 10 s"),
    }

    enum class State { PENDING, ACTIVE, DONE, FAILED }

    data class Row(val step: Step, val state: State, val detail: String, val startMs: Long, val endMs: Long) {
        /** How long it took, or has taken so far at [now]; 0 while pending. */
        fun elapsedMs(now: Long): Long = when (state) {
            State.PENDING -> 0
            State.ACTIVE -> now - startMs
            else -> endMs - startMs
        }
    }

    data class Snapshot(val rows: List<Row>, val sent: Long, val total: Long, val bytesPerSecond: Double, val finished: Boolean, val failed: Step?) {
        /** The upload's share done, 0..1; 0 until its size is known. */
        val fraction: Float get() = if (total > 0) (sent.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
        /** True when the install failed before the DashKit took the new image: what it ran before still runs. */
        val oldFirmwareRuns: Boolean get() = failed != null && failed <= Step.CHECK
        val active: Row? get() = rows.firstOrNull { it.state == State.ACTIVE }
    }

    private val rows = Step.entries.map { Row(it, State.PENDING, "", 0, 0) }.toMutableList()
    private var sent = 0L
    private var total = 0L
    private var uploadStartMs = 0L
    private var uploadStartBytes = 0L
    private var finished = false
    private var failed: Step? = null

    /** Makes [step] the active one; steps before it that are still open count as done. */
    @Synchronized fun start(step: Step, detail: String = "") {
        if (finished) return
        val now = clock()
        for (i in 0 until step.ordinal) close(i, State.DONE, null, now)
        if (rows[step.ordinal].state == State.PENDING) rows[step.ordinal] = rows[step.ordinal].copy(state = State.ACTIVE, detail = detail, startMs = now)
        else if (detail.isNotEmpty()) detail(step, detail)
    }

    @Synchronized fun detail(step: Step, text: String) {
        rows[step.ordinal] = rows[step.ordinal].copy(detail = text)
    }

    /** [step] (and every open step before it) done; the last step done finishes the install. */
    @Synchronized fun done(step: Step, detail: String? = null) {
        if (finished) return
        val now = clock()
        if (rows[step.ordinal].state == State.PENDING) rows[step.ordinal] = rows[step.ordinal].copy(startMs = now)
        for (i in 0..step.ordinal) close(i, State.DONE, if (i == step.ordinal) detail else null, now)
        if (step == Step.entries.last()) finished = true
    }

    /** [step] failed with [why]; the install ends there. Open steps before it count as done. */
    @Synchronized fun fail(step: Step, why: String) {
        if (finished) return
        val now = clock()
        if (rows[step.ordinal].state == State.PENDING) rows[step.ordinal] = rows[step.ordinal].copy(startMs = now)
        for (i in 0 until step.ordinal) close(i, State.DONE, null, now)
        rows[step.ordinal] = rows[step.ordinal].copy(state = State.FAILED, detail = why, endMs = now)
        failed = step
        finished = true
    }

    /** The DashKit took [bytes] of [size] ("B" lines): the rate counts from the first report on. */
    @Synchronized fun uploaded(bytes: Long, size: Long) {
        if (uploadStartMs == 0L) { uploadStartMs = clock(); uploadStartBytes = bytes }
        sent = bytes
        total = size
    }

    /** The step that is running, or null when none is (not started, or finished). */
    @Synchronized fun current(): Step? = rows.firstOrNull { it.state == State.ACTIVE }?.step

    @Synchronized fun snapshot(): Snapshot {
        val seconds = (clock() - uploadStartMs) / 1000.0
        val rate = if (uploadStartMs == 0L || seconds <= 0) 0.0 else (sent - uploadStartBytes) / seconds
        return Snapshot(rows.toList(), sent, total, rate, finished, failed)
    }

    private fun close(index: Int, state: State, detail: String?, now: Long) {
        val row = rows[index]
        if (row.state != State.ACTIVE && row.state != State.PENDING) return
        rows[index] = row.copy(state = state, detail = detail ?: row.detail, startMs = if (row.state == State.PENDING) now else row.startMs, endMs = now)
    }

    companion object {
        /** "B <bytes> <size>" from dashkitd: bytes the DashKit took so far and the image's size; null for any other line. */
        fun bytesLine(line: String): Pair<Long, Long>? {
            val parts = line.trim().split(' ')
            if (parts.size != 3 || parts[0] != "B") return null
            val bytes = parts[1].toLongOrNull() ?: return null
            val size = parts[2].toLongOrNull() ?: return null
            return if (size > 0 && bytes in 0..size) bytes to size else null
        }
    }
}
