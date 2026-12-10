package com.ehoeve.canlens.core

/**
 * How far an install of DashKit firmware through the comma got, step by step, each with its state, a detail line and
 * when it started and ended; the upload's bytes and rate; the DashKit's log lines, each under the step it came in. Fed from the install's own thread, read as [snapshot]s from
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

    data class Snapshot(
        val rows: List<Row>, val sent: Long, val total: Long, val bytesPerSecond: Double, val finished: Boolean, val failed: Step?,
        /** True when the install failed and the DashKit still runs what it ran before. */
        val oldFirmwareRuns: Boolean,
        /** The DashKit's log lines, oldest first, the last [LOG_LINES], each with the step it came in. */
        val log: List<Pair<Step, String>>,
        /** The commit the new build names (its `V` line), when it gives one. */
        val commit: String? = null,
        /** Facts for the shared report that the short step lines leave out (slots, reset), in order. */
        val facts: List<String> = emptyList(),
    ) {
        /** The upload's share done, 0..1; 0 until its size is known. */
        val fraction: Float get() = if (total > 0) (sent.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
        val active: Row? get() = rows.firstOrNull { it.state == State.ACTIVE }
        fun log(step: Step): List<String> = log.filter { it.first == step }.map { it.second }

        /**
         * The install in one line once it ended, null before: `Installed 0.3.2 (79567d3) · confirmed valid`, or the
         * failed step with what runs now. [version] is the image's own (its esp_app_desc_t).
         */
        fun summary(version: String): String? = when {
            !finished -> null
            failed != null -> "${failed.title} failed · " + if (oldFirmwareRuns) "the old firmware still runs" else "check which firmware it runs"
            // the last step's own line says how it ended: "Confirmed valid" or "Still up after 10 s"
            else -> "Installed ${version.ifEmpty { "the new firmware" }}" + (commit?.takeIf { it != version }?.let { " ($it)" } ?: "") +
                rows.last().detail.takeIf { it.isNotEmpty() }?.let { " · " + it.replaceFirstChar(Char::lowercaseChar) }.orEmpty()
        }
    }

    private val rows = Step.entries.map { Row(it, State.PENDING, "", 0, 0) }.toMutableList()
    private var sent = 0L
    private var total = 0L
    private var uploadStartMs = 0L
    private var uploadStartBytes = 0L
    /** When the last byte was taken: the rate stays what it was then. */
    private var uploadEndMs = 0L
    private var finished = false
    private var failed: Step? = null
    private var oldFirmware = false
    private val log = ArrayDeque<Pair<Step, String>>()
    private var commit: String? = null
    private val facts = ArrayList<String>()

    /** A fact for the shared report only (which slot, which reset): the dialog's lines stay short. */
    @Synchronized fun fact(text: String) { facts += text }

    /** The new build named [commit] in its `V` line. */
    @Synchronized fun commit(commit: String?) { this.commit = commit }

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

    /**
     * [step] failed with [why]; the install ends there. Open steps before it count as done. [oldFirmware]: the DashKit
     * still runs what it ran before (by default, when it failed before the DashKit took the image).
     */
    @Synchronized fun fail(step: Step, why: String, oldFirmware: Boolean = step <= Step.CHECK) {
        if (finished) return
        val now = clock()
        if (rows[step.ordinal].state == State.PENDING) rows[step.ordinal] = rows[step.ordinal].copy(startMs = now)
        for (i in 0 until step.ordinal) close(i, State.DONE, null, now)
        rows[step.ordinal] = rows[step.ordinal].copy(state = State.FAILED, detail = why, endMs = now)
        failed = step
        this.oldFirmware = oldFirmware
        finished = true
    }

    /** A line of the DashKit's log, under the step that is running (the last one started, once finished). */
    @Synchronized fun log(line: String) {
        val step = rows.firstOrNull { it.state == State.ACTIVE }?.step ?: rows.lastOrNull { it.state != State.PENDING }?.step ?: Step.FIND
        if (log.size == LOG_LINES) log.removeFirst()
        log.addLast(step to line)
    }

    /** The DashKit took [bytes] of [size] ("B" lines): the rate counts from the first report on. */
    @Synchronized fun uploaded(bytes: Long, size: Long) {
        if (uploadStartMs == 0L) { uploadStartMs = clock(); uploadStartBytes = bytes }
        sent = bytes
        total = size
        if (bytes >= size && uploadEndMs == 0L) {
            uploadEndMs = clock()
            // from the step's start: dashkitd's first report comes only after the first 16 KiB
            val from = rows[Step.UPLOAD.ordinal].startMs.takeIf { it > 0 } ?: uploadStartMs
            detail(Step.UPLOAD, "Uploaded ${size / 1024} KiB in %.1f s".format(java.util.Locale.US, (uploadEndMs - from) / 1000.0))
        }
    }

    /** The step that is running, or null when none is (not started, or finished). */
    @Synchronized fun current(): Step? = rows.firstOrNull { it.state == State.ACTIVE }?.step

    @Synchronized fun snapshot(): Snapshot {
        val seconds = ((if (uploadEndMs != 0L) uploadEndMs else clock()) - uploadStartMs) / 1000.0
        val rate = if (uploadStartMs == 0L || seconds <= 0) 0.0 else (sent - uploadStartBytes) / seconds
        return Snapshot(rows.toList(), sent, total, rate, finished, failed, failed != null && oldFirmware, log.toList(), commit, facts.toList())
    }

    private fun close(index: Int, state: State, detail: String?, now: Long) {
        val row = rows[index]
        if (row.state != State.ACTIVE && row.state != State.PENDING) return
        rows[index] = row.copy(state = state, detail = detail ?: row.detail, startMs = if (row.state == State.PENDING) now else row.startMs, endMs = now)
    }

    companion object {
        const val LOG_LINES = 300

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
