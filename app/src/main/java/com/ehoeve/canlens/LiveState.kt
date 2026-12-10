package com.ehoeve.canlens

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ehoeve.canlens.core.CandumpStream
import com.ehoeve.canlens.core.CommaFinder
import com.ehoeve.canlens.core.CommaStatus
import com.ehoeve.canlens.core.DashKitStatus
import com.ehoeve.canlens.core.EspImage
import com.ehoeve.canlens.core.FirmwareLog
import com.ehoeve.canlens.core.InstallSteps
import com.ehoeve.canlens.core.CommaStream
import com.ehoeve.canlens.core.FrameSink
import com.ehoeve.canlens.core.FrameStore
import com.ehoeve.canlens.core.Reconnect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import androidx.core.content.edit

enum class LiveSource { NONE, COMMA, DASHKIT }

/** dashkitd's firmware install port on the comma. */
const val COMMA_INSTALL_PORT = 62402
/** After "O,ok": lines of the old firmware still in flight, then how long the new one's "V" and "M" lines may take. */
private const val OLD_LINES_MS = 1_000L
private const val VERIFY_MS = 60_000L
/** The firmware marks itself good 10 s after it is up: metrics after that say it keeps the new slot. */
private const val STAYS_MS = 10_000L
private const val STAYS_SLACK_MS = 15_000L

/** Phone sensor frames waiting for the car's to pass their time: a few seconds of them; older ones go first. */
private const val MAX_PENDING = 1000

/**
 * The live stream into [store] and its recording. [onStart] runs when a stream begins, after the store was emptied;
 * [onFrames] a few times a second while frames arrive.
 */
class LiveState(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val scope: CoroutineScope,
    private val store: FrameStore,
    private val report: (String) -> Unit,
    private val onStart: () -> Unit,
    private val onFrames: () -> Unit,
) {
    var source by mutableStateOf(LiveSource.NONE); private set
    var recording by mutableStateOf<String?>(null); private set
    var commaAddress by mutableStateOf(preferences.getString("comma", "") ?: ""); private set
    /** Whether a stream also carries the phone's sensors, as bus [PhoneSensors.PHONE_BUS]. */
    private val phoneSensorsState = mutableStateOf(preferences.getBoolean("phoneSensors", true))
    var phoneSensors: Boolean
        get() = phoneSensorsState.value
        set(value) { phoneSensorsState.value = value; preferences.edit { putBoolean("phoneSensors", value) } }
    /** Whether a stream starts its recording by itself, at its first frame. */
    private val autoRecordState = mutableStateOf(preferences.getBoolean("autoRecord", true))
    /** A stream that starts its recording at its first frame, so no file is made for a stream that gets no frames. */
    private var pendingAutoRecord = false
    /** A recording starts at the stream's first frame (*Record when a stream starts*). */
    val recordingArmed: Boolean get() = pendingAutoRecord
    var autoRecord: Boolean
        get() = autoRecordState.value
        set(value) { autoRecordState.value = value; preferences.edit { putBoolean("autoRecord", value) } }

    init {
        // left by the DashKit's Wi-Fi link, which its firmware no longer has: the install key, the hotspot's name, its address
        preferences.edit { remove("wifiKey"); remove("wifiSsid"); remove("dashKitWifi") }
    }

    /** The last recording of the stream that is, or was last, running: what a session can reopen of it. */
    var recorded: Uri? = null

    /** The DashKit on USB while that is the live source: the way to ask it to transmit. */
    @Volatile var dashKit: DashKitUsb? = null; private set
    /** The comma's own stats and log while it is the live source (from its bridge, when that publishes them). */
    @Volatile var comma: CommaStatus? = null; private set
    /** The DashKit's stats and log while streaming from a comma it is plugged into (dashkitd passes them on). */
    @Volatile var commaDashKit: DashKitStatus? = null; private set

    private var job: Job? = null
    private var connection: Closeable? = null
    /** The phone's sensors, running only while the car's frames come; [sensorWrite] is where they write, null when off. Under the store's lock. */
    private var sensors: PhoneSensors? = null
    private var sensorWrite: ((Int, ByteArray, Long) -> Unit)? = null
    /** When the stream's latest frame came in (System.nanoTime), and the frames it got, under the store's lock. */
    private var streamNanos = 0L
    private var streamFrames = 0L
    /** Whether a frame came in during the last half second: a stream that stalled says nothing about the car now. */
    val flowing: Boolean get() = synchronized(store) { System.nanoTime() - streamNanos < 500_000_000L }
    @Volatile private var recorder: Recorder? = null
    /** Frames in the recording's file so far: a new file starts at 3/4 of what this phone loads at once, so every file opens whole. */
    private var recordedFrames = 0L
    /** Changes with every stream start and stop, so a stream that is still shutting down can't write into the next one's data. */
    @Volatile private var generation = 0
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * [address] is where the comma was last, optionally with `:port` when its `can` service isn't on the default port;
     * empty for where it was found last. Each time the stream (re)connects, the addresses it was found at are tried
     * first; a comma that no longer answers there is looked for on the phone's Wi-Fi and hotspot, and its new address kept.
     */
    fun startComma(address: String) {
        // empty: where it was found last time
        val where = address.trim().ifEmpty { commaAddress.trim() }
        val port = where.substringAfter(':', "").trim().toIntOrNull() ?: CommaStream.cerealPort("can")
        // the typed address, then wherever it was found since: a reconnect tries that first
        val known = listOf(where.substringBefore(':').trim()).filter { it.isNotEmpty() }.toMutableList()
        // the network sweep for it, at most once a minute: each is 64 threads knocking on every neighbour
        var sweptNanos = 0L
        var swept = false
        start(LiveSource.COMMA, "comma") { sink, mine ->
            val sweep = !swept || Reconnect.maySweep((System.nanoTime() - sweptNanos) / 1_000_000)
            val host = findComma(known, port, sweep) { swept = true; sweptNanos = System.nanoTime() }
            // the DashKit's chassis bus, from dashkitd on the comma, as bus 3; a comma without it just has no bus 3.
            // It is connected again while the comma's stream runs: it ends after a quiet spell, and the car's bus may sleep.
            val dashKitStatus = DashKitStatus().also { s -> s.onLine = { recorder?.note("dashkit", it) } }
            commaDashKit = dashKitStatus
            val chassis = Reconnecting(2000, { CandumpStream(host, status = dashKitStatus) }) { stream, _ -> stream.run(sink) }
            // its stats and log, a connection per service; a bridge that doesn't publish them just leaves them empty.
            // carState too: openpilot's reading of the car, as bus 8 frames (onroad only)
            val status = CommaStatus().also { s -> s.onLine = { recorder?.note("comma", it) } }
            comma = status
            // a bridge without a service: no busy retrying
            val services = (CommaStatus.SERVICES + "carState").map { service ->
                Reconnecting(10_000, { CommaStream(host, CommaStream.cerealPort(service), 60_000) }) { stream, _ ->
                    if (service == "carState") stream.run(sink) else stream.run(status::read)
                }
            }
            try { CommaStream(host, port).held(mine).use { it.run(sink) } } finally {
                chassis.close(); services.forEach { it.close() }
                if (comma === status) comma = null
                if (commaDashKit === dashKitStatus) commaDashKit = null
            }
        }
    }

    /**
     * [known]: addresses to try first, most recent first; only the stream's reconnect loop uses it, one call at a time.
     * The Wi-Fi and hotspot are swept only when [sweep]; [swept] is called when one starts.
     */
    private fun findComma(known: MutableList<String>, port: Int, sweep: Boolean, swept: () -> Unit): String {
        val resolved = known.map { runCatching { InetAddress.getByName(it) }.getOrNull() }
        val located = if (sweep) CommaFinder.locate(resolved.filterNotNull(), CommaFinder::neighbours, port, { swept(); scope.launch { report("Looking for the comma on this phone's Wi-Fi and hotspot") } })
            else CommaFinder.locate(resolved.filterNotNull(), { emptyList() }, port)
        val found = located?.hostAddress
            ?: throw IOException(if (sweep) "no comma found on this phone's Wi-Fi or hotspot (is its bridge running?)" else "no comma at its last address (the Wi-Fi is searched again within a minute)")
        // still where it was tried first (a typed name too): nothing to save
        if (resolved.firstOrNull()?.hostAddress == found) return found
        known.remove(found); known.add(0, found)
        if (known.size > 3) known.removeAt(3)
        val saved = if (port == CommaStream.cerealPort("can")) found else "$found:$port"
        preferences.edit { putString("comma", saved) }
        scope.launch { commaAddress = saved; report("Found the comma at $found") }
        return found
    }

    fun startDashKit() = start(LiveSource.DASHKIT, "DashKit USB") { sink, mine ->
        // published as the transmit link only once the port is ours, and taken back when the stream ends
        DashKitUsb(context).held(mine).use { usb ->
            usb.status.onLine = { recorder?.note("dashkit", it) }
            try { usb.run(sink) { if (mine == generation) dashKit = usb } } finally { if (dashKit === usb) dashKit = null }
        }
    }

    /**
     * Installs the firmware in [uri] into the DashKit's other OTA slot over USB, as DashPilot does over Bluetooth (it
     * goes back to the old one if the new one doesn't start). Ends a stream first.
     */
    fun flash(uri: Uri) {
        stop()
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val image = (context.contentResolver.openInputStream(uri) ?: throw IOException("can't read the file")).use { it.readBytes() }
                // an ESP32 app image starts with 0xE9: anything else is the wrong file (a zip, an APK)
                if (image.isEmpty() || image[0] != 0xE9.toByte()) throw IOException("that isn't a firmware image (.bin)")
                val progress = { percent: Int -> scope.launch { report("Installing over USB: $percent %") }; Unit }
                DashKitUsb(context).flash(image, progress)
            }
            // queued like the progress reports, so it comes after the last of them
            scope.launch {
                report(result.fold({ if (it == "O,ok") "Firmware installed over USB: the DashKit is restarting" else "Not installed: ${it.removePrefix("O,error ")}" }, { "Not installed: ${it.message}" }))
            }
        }
    }

    /** An install through the comma is under way: a second one waits for it. */
    var commaInstalling by mutableStateOf(false); private set
    /** The last install through the comma, step by step; null until one ran or after [clearInstall]. */
    var install by mutableStateOf<InstallSteps.Snapshot?>(null); private set
    /** What that install puts on the DashKit. */
    var installApp by mutableStateOf<EspImage.App?>(null); private set
    /** The install's progress was put away; the install itself goes on. */
    var installHidden by mutableStateOf(false)

    fun clearInstall() { if (!commaInstalling) { install = null; installApp = null } }
    fun hideInstall() { installHidden = true }

    /**
     * Installs [image] (checked with [EspImage.problem], described by [app]) into the DashKit plugged into the comma,
     * through dashkitd's install port ([COMMA_INSTALL_PORT]): the comma checks [token] and the image's sha256, then runs
     * the firmware's own USB install; also while driving, and with or without a live stream. The comma is at [address]
     * (as typed; empty: where it was found last, else looked for on the phone's Wi-Fi and hotspot). Its own connection
     * to dashkitd's DashKit lines ([CandumpStream.PORT]) follows the restart into the new build. Each step goes to
     * [install]; [InstallService] keeps it going, with its progress in a notification, while the app is out of view.
     */
    fun flashThroughComma(image: ByteArray, app: EspImage.App, token: String, address: String) {
        when {
            commaInstalling -> { installHidden = false; report("An install through the comma is already running"); return }
            token.isBlank() || token.any { it.isWhitespace() } -> { report("Not installed: enter the comma's install token"); return }
        }
        val steps = InstallSteps()
        commaInstalling = true
        installApp = app
        installHidden = false
        install = steps.snapshot()
        InstallService.begin(context)
        val update = { scope.launch { install = steps.snapshot(); InstallService.show(context, steps.snapshot(), app) }; Unit }
        val typed = address.trim().ifEmpty { commaAddress.trim() }.substringBefore(':').trim()
        scope.launch(Dispatchers.IO) {
            var watch: DashKitWatch? = null
            try {
                steps.start(InstallSteps.Step.FIND, if (typed.isNotEmpty()) "Trying $typed" else "Searching this phone's Wi-Fi and hotspot")
                update()
                val host = typed.ifEmpty {
                    CommaFinder.locate(emptyList(), CommaFinder::neighbours, CommaStream.cerealPort("can"))?.hostAddress
                        ?: throw IOException("no comma found on this phone's Wi-Fi or hotspot: type its address")
                }
                steps.done(InstallSteps.Step.FIND, "At $host")
                steps.start(InstallSteps.Step.ACCEPT, "Asking dashkitd")
                update()
                // watching from before the install: dashkitd's line feed goes quiet while it installs, then the restart's lines come
                watch = DashKitWatch(host)
                val facts = InstallFacts()
                val answer = sendToComma(host, image, token, steps, update, facts)
                when {
                    answer == "O,ok" -> {
                        steps.done(InstallSteps.Step.CHECK, "Verified")
                        verifyInstall(app, watch.status, steps, update, answered = true, facts)
                    }
                    // its port went away after the image with no answer: its build line says whether the install took
                    answer == "O,restarted" -> {
                        steps.done(InstallSteps.Step.CHECK, "It restarted without answering")
                        verifyInstall(app, watch.status, steps, update, answered = false, facts)
                    }
                    answer.startsWith("R ") ->
                        if (steps.current() == InstallSteps.Step.ACCEPT) steps.fail(InstallSteps.Step.ACCEPT, "Refused: ${answer.removePrefix("R ")}")
                        else steps.fail(steps.current() ?: InstallSteps.Step.UPLOAD, "The comma refused the image: ${answer.removePrefix("R ")}")
                    else -> steps.fail(steps.current() ?: InstallSteps.Step.CHECK,
                        "The DashKit said: ${answer.removePrefix("O,error").trim().ifEmpty { "error" }}")
                }
            } catch (e: Exception) {
                steps.fail(steps.current() ?: InstallSteps.Step.FIND, e.message ?: e.javaClass.simpleName)
            } finally {
                watch?.close()
            }
            val end = steps.snapshot()
            scope.launch {
                install = end
                commaInstalling = false
                InstallService.finish(context, end, app)
                report(installSummary(end, app))
            }
        }
    }

    /** dashkitd's DashKit lines ("V", "M", …) into [status] until [close], connecting again whenever the feed drops. */
    private class DashKitWatch(host: String) : Closeable {
        val status = DashKitStatus()
        private val feed = Reconnecting(1000, { CandumpStream(host, status = status) }, "DashKitWatch") { stream, going ->
            stream.run { _, _, _, _, _, _ -> going() }
        }

        override fun close() = feed.close()
    }

    /**
     * A stream that is opened again [pauseMs] after each end until [close]: [open] makes it, [run] reads it on a thread of its
     * own (`going` is false once closed). Closing ends the stream being read.
     */
    private class Reconnecting<S : Closeable>(
        pauseMs: Long,
        open: () -> S,
        name: String? = null,
        run: (S, going: () -> Boolean) -> Unit,
    ) : Closeable {
        private val done = AtomicBoolean()
        private val current = AtomicReference<S?>()

        init {
            val going = { !done.get() }
            thread(isDaemon = true, name = name) {
                while (!done.get()) {
                    val stream = open()
                    current.set(stream)
                    if (done.get()) { stream.close(); break }
                    runCatching { run(stream, going) }
                    if (!done.get()) runCatching { Thread.sleep(pauseMs) }
                }
            }
        }

        override fun close() { done.set(true); current.get()?.close() }
    }

    /**
     * One install request on dashkitd's port, its answers into [steps]; returns the final line ("O,ok", "O,error …" or
     * "R …"). Upload progress is what the DashKit took ("B" lines, from its "K"s), not what went into the socket.
     */
    private fun sendToComma(host: String, image: ByteArray, token: String, steps: InstallSteps, update: () -> Unit, facts: InstallFacts): String =
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, COMMA_INSTALL_PORT), 5_000)
            // the DashKit's check after the last chunk takes a while: dashkitd waits up to 180 s for it
            socket.soTimeout = 200_000
            val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
            val output = socket.getOutputStream()
            output.write("OTA ${image.size} ${EspImage.sha256(image)} $token\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            // "S" before the image: a refusal comes instead, before anything large is sent
            val first = input.readLine()?.trim() ?: throw IOException("the comma closed the connection (is dashkitd's install port running?)")
            if (first != "S") return@use first
            steps.done(InstallSteps.Step.ACCEPT, "Accepted")
            steps.start(InstallSteps.Step.UPLOAD, "Sending ${image.size / 1024} KiB")
            update()
            output.write(image)
            output.flush()
            var line = ""
            var before: String
            do {
                before = line
                line = input.readLine()?.trim() ?: throw IOException("the comma closed the connection without an answer")
                val bytes = InstallSteps.bytesLine(line)
                when {
                    bytes != null -> {
                        // the bar and its line show how far; the step's line becomes "Uploaded … in … s" at the end
                        steps.uploaded(bytes.first, bytes.second)
                        update()
                    }
                    line == "W" -> { steps.start(InstallSteps.Step.CHECK, "Verifying"); update() }
                    line.startsWith("L ") -> { val text = line.removePrefix("L "); steps.log(text); facts.readUpdate(text, steps); update() }
                }
            } while (!line.startsWith("O,") && !line.startsWith("R "))
            // the new firmware's boot line, which dashkitd relays as the last line before "O,restarted"; one logged
            // earlier, during the upload, is the old firmware's (the DashKit logs it again whenever a host starts talking)
            if (line == "O,restarted" && before.startsWith("L ")) facts.readBoot(before.removePrefix("L "))
            line
        }

    /**
     * What the DashKit's own log said during an install and after its restart (firmware with update and boot lines;
     * older firmware says none of it, and the build and metrics lines decide alone). Written by the install's thread.
     */
    private class InstallFacts {
        /** The slot it writes, and the one it said it boots next. */
        var target: String? = null
        var next: String? = null
        /** Since the restart: the latest boot line, a reset reason, and whether it marked the new firmware valid. */
        var boot: FirmwareLog.Boot? = null
        var reset: Int? = null
        var confirmed = false

        fun readUpdate(line: String, steps: InstallSteps) {
            when (val u = FirmwareLog.update(line) ?: return) {
                is FirmwareLog.Update.Begin -> { target = u.slot; steps.fact("Writing ${u.bytes / 1024} KiB into ${u.slot}") }
                FirmwareLog.Update.Written -> steps.start(InstallSteps.Step.CHECK, "Verifying")
                is FirmwareLog.Update.Verified -> { next = u.slot; steps.fact("Verified; boots ${u.slot} next") }
                is FirmwareLog.Update.Stopped -> steps.detail(steps.current() ?: InstallSteps.Step.CHECK, "Stopped at ${u.got / 1024} KiB: ${u.why}")
                is FirmwareLog.Update.Restarting -> if (!u.answered) steps.detail(InstallSteps.Step.CHECK, "Restarting; its answer couldn't be sent")
            }
        }

        fun readBoot(line: String) {
            FirmwareLog.resetReason(line)?.let { reset = it; confirmed = false }
            FirmwareLog.boot(line)?.let { boot = it; reset = it.reset; confirmed = false }
            if (FirmwareLog.confirmed(line)) confirmed = true
        }

        /** Why the boot line says the install didn't take, or null. */
        fun bootProblem(): String? {
            val b = boot ?: return null
            val slot = next ?: target
            val reason = FirmwareLog.resetName(b.reset)
            return when {
                b.crashed -> "It restarted after a $reason and runs ${b.running}" + (b.lastInvalid?.let { "; $it is marked failed" } ?: "")
                slot != null && b.lastInvalid == slot -> "It went back to ${b.running}: $slot was marked failed (reset: $reason)"
                slot != null && b.running != slot -> "It booted ${b.running}, not $slot (reset: $reason)"
                else -> null
            }
        }

        /** True when the boot line says it runs the slot just written. */
        fun runsTarget(): Boolean = boot.let { it != null && it.running == (next ?: target) }
    }

    /**
     * After "O,ok" the DashKit restarts into the new slot. It is back at its first line; its boot line (newer firmware)
     * names the slot it runs, the reset reason and a slot that failed; its "V" line names the build. Running: an "M" after
     * the new build. Still up: it said "app confirmed valid" (newer firmware), else metrics [STAYS_MS] on with the build
     * unchanged (the "V" line repeats; another build there means it went back). [answered]: it said "O,ok" (else it
     * restarted without a word). Its log lines from here on go under the steps.
     */
    private fun verifyInstall(app: EspImage.App, status: DashKitStatus, steps: InstallSteps, update: () -> Unit, answered: Boolean, facts: InstallFacts) {
        steps.start(InstallSteps.Step.RESTART, "Waiting for it to come back")
        update()
        var seenLog = status.logLines
        fun pump() {
            val count = status.logLines
            val fresh = (count - seenLog).toInt()
            if (fresh <= 0) return
            for (line in status.log().takeLast(fresh)) { steps.log(line); facts.readBoot(line) }
            seenLog = count
            update()
        }
        // a boot line that says the new firmware isn't the one running ends the install there
        fun bootFailed(): Boolean {
            val why = facts.bootProblem() ?: return false
            steps.fail(steps.current() ?: InstallSteps.Step.BUILD, why, oldFirmware = !facts.runsTarget())
            return true
        }
        // the old firmware's last lines, from before its restart, still come through for a moment
        Thread.sleep(OLD_LINES_MS)
        val started = System.nanoTime()
        fun seconds() = (System.nanoTime() - started) / 1_000_000_000 + OLD_LINES_MS / 1000
        val builds = status.builds
        val metrics = status.metricsLines
        val until = started + VERIFY_MS * 1_000_000
        var metricsAtBuild = -1L
        var runningAt = 0L
        while (System.nanoTime() < until) {
            pump()
            if (bootFailed()) return
            if (steps.current() == InstallSteps.Step.RESTART && (facts.boot != null || facts.reset != null || status.builds > builds || status.metricsLines > metrics)) {
                facts.boot?.let { b -> steps.fact("Booted ${b.running} (${b.state}), reset: ${FirmwareLog.resetName(b.reset)}") }
                    ?: facts.reset?.let { steps.fact("Reset: ${FirmwareLog.resetName(it)}") }
                steps.done(InstallSteps.Step.RESTART, "Back after ${seconds()} s")
                steps.start(InstallSteps.Step.BUILD, "Waiting for its build")
                update()
            }
            val bootBuild = facts.boot?.takeIf { facts.runsTarget() }?.build
            if (metricsAtBuild < 0 && (status.builds > builds || bootBuild != null)) {
                val said = bootBuild ?: status.build
                if (!EspImage.sameBuild(said, app)) {
                    pump()
                    steps.fail(InstallSteps.Step.BUILD,
                        if (answered) "It says it runs $said, not ${app.build}: it went back to its old firmware"
                        else "It runs $said, not ${app.build}: the install didn't take", oldFirmware = true)
                    return
                }
                val commit = EspImage.commitOf(said)
                steps.commit(commit)
                steps.fact("Runs $said" + (facts.boot?.let { " from ${it.running}" } ?: ""))
                steps.done(InstallSteps.Step.BUILD, "Runs the new build" + (commit?.let { " ($it)" } ?: ""))
                steps.start(InstallSteps.Step.RUNNING, "Waiting for it to report")
                metricsAtBuild = status.metricsLines
                update()
            }
            if (metricsAtBuild >= 0 && status.metricsLines > metricsAtBuild) {
                steps.done(InstallSteps.Step.RUNNING, "Reporting")
                runningAt = System.nanoTime()
                break
            }
            Thread.sleep(250)
        }
        if (runningAt == 0L) {
            pump()
            if (bootFailed()) return
            val waited = (VERIFY_MS + OLD_LINES_MS) / 1000
            when (steps.current()) {
                InstallSteps.Step.RESTART -> steps.fail(InstallSteps.Step.RESTART, "Nothing came from the DashKit within $waited s: check it, and dashkitd on the comma")
                InstallSteps.Step.BUILD -> steps.fail(InstallSteps.Step.BUILD, "It reports again but didn't say its build within $waited s")
                else -> steps.fail(InstallSteps.Step.RUNNING, "It said its build but no metrics line came within $waited s")
            }
            return
        }
        val withBootLines = facts.boot != null
        steps.start(InstallSteps.Step.STAYS, if (withBootLines) "Waiting for it to confirm" else "Watching it for ${STAYS_MS / 1000} s")
        update()
        val buildsRunning = status.builds
        var metricsAtMark = -1L
        val giveUp = runningAt + (STAYS_MS + STAYS_SLACK_MS) * 1_000_000
        while (System.nanoTime() < giveUp) {
            pump()
            if (bootFailed()) return
            if (facts.confirmed) {
                steps.done(InstallSteps.Step.STAYS, "Confirmed valid")
                return
            }
            // the "V" line repeats; another build in it means it restarted into the old one
            if (status.builds > buildsRunning && !EspImage.sameBuild(status.build, app)) {
                steps.fail(InstallSteps.Step.STAYS, "It went back to ${status.build}: the new firmware didn't stay up", oldFirmware = true)
                return
            }
            if (!withBootLines) {
                if (metricsAtMark < 0 && System.nanoTime() - runningAt >= STAYS_MS * 1_000_000) metricsAtMark = status.metricsLines
                if (metricsAtMark >= 0 && status.metricsLines > metricsAtMark) {
                    steps.done(InstallSteps.Step.STAYS, "Kept running")
                    return
                }
            }
            Thread.sleep(250)
        }
        steps.fail(InstallSteps.Step.STAYS,
            if (withBootLines) "It didn't confirm the new firmware within ${(STAYS_MS + STAYS_SLACK_MS) / 1000} s: it may still go back to the old one"
            else "No metrics line after ${STAYS_MS / 1000} s: it may have stopped or restarted")
    }

    private fun installSummary(end: InstallSteps.Snapshot, app: EspImage.App): String {
        val failed = end.failed ?: return end.summary(app.version).orEmpty()
        val why = end.rows[failed.ordinal].detail
        return "Install stopped at \"${failed.title}\": $why" + if (end.oldFirmwareRuns) " (the DashKit still runs its old firmware)" else ""
    }

    /** Restarts the DashKit on USB (its reset line), ending a USB stream first: the port is needed for it. */
    fun restartDashKit() {
        if (source == LiveSource.DASHKIT) stop()
        scope.launch(Dispatchers.IO) {
            val problem = DashKitUsb(context).restart()
            withContext(Dispatchers.Main) { report(problem?.let { "Restart: $it" } ?: "The DashKit is restarting: it's back in a few seconds") }
        }
    }

    /**
     * Makes this the connection of stream [mine], for [stop] to close; when that stream was stopped meanwhile (a
     * thread of an old stream still connecting), closes it instead and ends that thread.
     */
    private fun <T : Closeable> T.held(mine: Int): T {
        synchronized(this@LiveState) { if (mine == generation) { connection = this; return this } }
        runCatching { close() }
        throw IOException("stopped")
    }

    private fun start(from: LiveSource, name: String, connect: (FrameSink, Int) -> Unit) {
        stop()
        LiveService.title = { (if (recording != null) "Recording · " else "Live · ") + name }
        LiveService.status = { "${store.frameCount} frames, ${store.messages.size} messages" + (recording?.let { " · Download/CANLens/$it" } ?: "") }
        LiveService.stop = { stop() }
        // first: Android may refuse the service (started from the background), and then nothing on screen has changed
        try { LiveService.begin(context) } catch (e: Exception) {
            LiveService.stop = null; LiveService.status = null; LiveService.title = null
            throw e
        }
        // under the store's lock, so a frame of the previous stream can't land after the clear
        val mine = synchronized(store) { store.clear(); ++generation }
        store.dropOldest = true
        recorded = null
        onStart()
        source = from
        // recordings wait to be uploaded until the stream ends
        Uploads.streamStarted()
        pendingAutoRecord = autoRecord
        report("Connecting to $name")
        // the phone's sensor frames, in the stream's clock (the phone's time less the measured offset), wait here until the
        // car's frames pass their time: in order with them and spaced as they were read, though the stream comes in bursts
        val pending = ArrayDeque<Pair<Long, Pair<Int, ByteArray>>>()
        // the store refused a frame (it is cut off): said once
        var refused = false
        val sink = FrameSink { time, bus, id, data, offset, length ->
            synchronized(store) {
                if (mine != generation) return@FrameSink false
                if (pendingAutoRecord && recorder == null) setRecording(true)
                recorder?.let { r ->
                    r.write(bus, id, data, offset, length)
                    // the recorder's own thread makes the new file: nothing here waits on storage
                    if (++recordedFrames >= store.maxChunks * 3L * FrameStore.CAPACITY / 4) { r.rollOver(); recordedFrames = 0 }
                }
                streamNanos = System.nanoTime()
                streamFrames++
                // the phone's sensors from the first car frame on, again after they rested (no frames for a while)
                if (sensors == null) sensorWrite?.let { write -> sensors = PhoneSensors(context, write).also { it.start() } }
                // the time of day of the stream's clock: the least delayed arrival sets it
                val wall = System.currentTimeMillis() * 1000 - time
                if (wall < store.wallOffsetMicros) store.wallOffsetMicros = wall
                while (pending.isNotEmpty() && pending.first().first <= time) {
                    val (at, frame) = pending.removeFirst()
                    store.frame(at, PhoneSensors.PHONE_BUS, frame.first, frame.second, 0, frame.second.size)
                }
                // the recording goes on when the screen's copy refuses a frame: refused, the connection would end, and each new
                // one would keep a single frame before ending too (a recording of 2 s gaps, 2026-12-10)
                if (!store.frame(time, bus, id, data, offset, length) && !refused) {
                    refused = true
                    scope.launch { report("$name: the screen holds no more frames of this stream; the recording goes on. Start the stream again to see them") }
                }
                true
            }
        }
        // started by the first car frame and rested when they stop (the comma off the hotspot, the car asleep): GPS at
        // 10 Hz for a stream that gets nothing is a battery's worst case, and the readings would only pile up
        val write: ((Int, ByteArray, Long) -> Unit)? = if (!phoneSensors) null else fun(id: Int, data: ByteArray, wallMicros: Long) {
            synchronized(store) {
                if (mine == generation && store.wallOffsetMicros != Long.MAX_VALUE && System.nanoTime() - streamNanos < 1_000_000_000L) {
                    recorder?.write(PhoneSensors.PHONE_BUS, id, data, 0, data.size)
                    pending.addLast(wallMicros - store.wallOffsetMicros to (id to data))
                    if (pending.size > MAX_PENDING) pending.removeFirst()
                }
            }
        }
        synchronized(store) { sensorWrite = write }
        job = scope.launch {
            launch(Dispatchers.IO) {
                // a stream that keeps failing tries again later each time, up to a minute apart
                var failures = 0
                while (isActive) {
                    val before = synchronized(store) { streamFrames }
                    val problem = try { connect(sink, mine); "stream ended" } catch (e: AccessRefused) {
                        // asking again every 2 s would pester the user: a refusal ends the stream
                        withContext(Dispatchers.Main) { if (isActive) { stop(); report("$name: ${e.message}. Stopped") } }
                        break
                    } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                    if (!isActive) break
                    failures = if (synchronized(store) { streamFrames } != before) 1 else failures + 1
                    val wait = Reconnect.delayMs(failures)
                    withContext(Dispatchers.Main) { report("$name: $problem. Retrying in ${wait / 1000} s") }
                    delay(wait)
                }
            }
            var seen = 0L
            // the stream's start, then its latest frame: with none for long, it ends, and the phone may sleep again
            var heard = System.nanoTime()
            var frames = 0L
            while (isActive) {
                delay(250)
                val count = store.frameCount
                if (count != seen) {
                    report("$name: $count frames, ${store.messages.size} messages" + (recording?.let { "\nRecording to Download/CANLens/$it" } ?: ""))
                    seen = count
                    onFrames()
                }
                val (got, resting) = synchronized(store) {
                    val idle = sensors?.takeIf { Reconnect.sensorsIdle((System.nanoTime() - streamNanos) / 1_000_000) }
                    if (idle != null) sensors = null
                    streamFrames to idle
                }
                // stopped outside the lock: a reading on its way waits on that lock
                resting?.stop()
                if (got != frames) { frames = got; heard = System.nanoTime() }
                if (Reconnect.giveUp((System.nanoTime() - heard) / 1_000_000)) {
                    stop()
                    report("$name: no frames for ${Reconnect.GIVE_UP_MS / 60_000} minutes. Stopped, so the phone can sleep")
                    break
                }
            }
        }
    }

    fun stop() {
        val old = synchronized(this) { generation++; connection.also { connection = null } }
        job?.cancel(); job = null
        // under the store's lock, after the generation moved on: a frame still in the sink can't start them again
        synchronized(store) { sensorWrite = null; sensors.also { sensors = null } }?.stop()
        runCatching { old?.close() }; dashKit = null
        setRecording(false)
        if (source != LiveSource.NONE) {
            source = LiveSource.NONE
            LiveService.stop = null; LiveService.status = null; LiveService.title = null
            LiveService.end(context)
            Uploads.streamStopped(context)
            report("Stopped: ${store.frameCount} frames kept")
        }
    }

    /**
     * Starts or ends the recording; from the main thread. Under the store's lock, which the stream's sink holds while it
     * writes a frame: no frame lands in a recorder that has been ended. Making and writing the files is the recorder's
     * own thread's work; what the screen shows of them is set here, on the main thread, as they come.
     */
    fun setRecording(on: Boolean): Unit = synchronized(store) {
        pendingAutoRecord = false
        if (on == (recorder != null)) return@synchronized
        recordedFrames = 0
        if (on) {
            lateinit var made: Recorder
            made = Recorder(context, if (source == LiveSource.COMMA) "comma" else "dashkit",
                onFile = { folder, name, uri -> main.post { if (recorder === made) { recording = "$folder/$name"; recorded = uri } } },
                onEnd = { problem -> if (problem != null) main.post { if (recorder === made) { setRecording(false); report("Recording stopped: $problem") } } },
            )
            recorder = made
            recording = made.folder + "/" + made.firstName
        } else {
            val old = recorder
            recorder = null; recording = null
            // its thread writes what is pending and closes the file, also from onCleared, when the scope is already cancelled
            old?.close()
        }
    }

    /** The recording's clock now, or null when not recording. */
    fun now(): Long? = recorder?.now()

    /** Writes a marker into the recording, if there is one. */
    fun mark(fileMicros: Long, note: String) { recorder?.marker(fileMicros, note) }
}
