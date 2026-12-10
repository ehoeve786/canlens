package com.ehoeve.canlens

import com.ehoeve.canlens.core.RemoteControl
import com.ehoeve.canlens.core.ApiAccess
import com.ehoeve.canlens.core.DbcMessage
import androidx.core.content.edit
import com.ehoeve.canlens.core.Suggestion
import com.ehoeve.canlens.core.Signal
import com.ehoeve.canlens.core.AutoDecode
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ehoeve.canlens.core.Align
import com.ehoeve.canlens.core.Analysis
import org.json.JSONArray
import org.json.JSONObject
import com.ehoeve.canlens.core.Naming
import com.ehoeve.canlens.core.NamingCredential
import com.ehoeve.canlens.core.NamingEndpoint
import com.ehoeve.canlens.core.NamingProvider
import com.ehoeve.canlens.core.BitSummary
import com.ehoeve.canlens.core.Export
import com.ehoeve.canlens.core.Fill
import com.ehoeve.canlens.core.Filter
import com.ehoeve.canlens.core.FrameSink
import com.ehoeve.canlens.core.FrameStore
import com.ehoeve.canlens.core.LogReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * The open data and what ties the parts together: loading logs, and resetting every part when other data comes.
 * The parts keep their own state: [dbc], [plot], [trace], [live], [signals], [tx]; [session] saves and restores all of it.
 */
class AppModel(application: Application) : AndroidViewModel(application) {
    private val context: Context get() = getApplication()
    private val preferences = application.getSharedPreferences("canlens", Context.MODE_PRIVATE)

    /** As many chunks as a quarter of what the phone has free holds: a merge holds its frames twice for a while. */
    // frames live outside the heap (shared memory), so the heap is all room for decoding and plotting what is loaded
    private val maxChunks = run {
        FrameStore.allocate = { size -> android.os.SharedMemory.create(null, size).use { it.mapReadWrite() } }  // the mapping outlives the closed descriptor
        val free = android.app.ActivityManager.MemoryInfo().also { (application.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(it) }.availMem
        (free / 4 / FrameStore.CHUNK_BUFFER_BYTES).toInt().coerceAtLeast(8)
    }
    val store = FrameStore(maxChunks)
    /** Where the open logs stopped loading (source clock), so the next part can be loaded; null when they loaded whole. */
    var nextPart: Long? by mutableStateOf(null); private set
    /** How many frames stamped [nextPart] the open part holds already: the next part reads past that many. */
    var nextSkip = 0; private set
    /** Set by Cancel while logs load: the reading stops, and what was read so far stays. */
    @Volatile var cancelling = false
    /** Goes up whenever the store's content changed; composables read it to refresh. */
    var revision by mutableIntStateOf(0); private set
    var status by mutableStateOf("Open a log or start a live stream")
    var busy by mutableStateOf(false); private set

    val plot = PlotState()
    val dbc = DbcState(application, preferences, viewModelScope, plot.keys) { status = it }
    val live = LiveState(application, preferences, viewModelScope, store, { status = it }, { liveStarted() }) { revision++ }
    val trace = TraceState(store, preferences) { live.source != LiveSource.NONE }
    val signals = SignalState(store, viewModelScope, dbc, trace, preferences, { live.source != LiveSource.NONE }) { status = it }
    /** A spoken test in the car; it records, so its markers land in the log as well. */
    val guided = GuidedTest(application, viewModelScope) { note -> addMarker(beginMarker(), note, remember = false) }
    val tx = TxState(application, store, viewModelScope, live, dbc)

    /**
     * Messages that copy the same id on a lower bus ([AutoDecode.decideCopies]): the Messages and Frames lists leave
     * them out unless [showCopies]. Each is decided once, off the main thread, at most every [COPIES_EVERY_MS], and not
     * while logs load; the verdicts go when other data is opened.
     */
    var copies by mutableStateOf<Set<FrameStore.Message>>(emptySet()); private set
    var showCopies by mutableStateOf(false)
    /** [copies] as the lists hide them: none while [showCopies]. */
    val hiddenCopies: Set<FrameStore.Message> get() = if (showCopies) emptySet() else copies

    init {
        viewModelScope.launch {
            // only this coroutine touches them; the work runs while it waits
            val verdicts = HashMap<FrameStore.Message, Boolean>()
            var owner = store.owner
            var loaded = false
            var messages: Array<FrameStore.Message>? = null
            var settled = false
            var source = live.source
            snapshotFlow { Triple(revision, busy, live.source) }.collect { (_, loading, streaming) ->
                if (loading) { loaded = true; return@collect }
                val now = store.messages
                // other data (a log opened or merged, a stream started): decided again. A load or merge that came and went
                // within [COPIES_EVERY_MS] is seen by its messages: a merge makes them all anew.
                if (loaded || owner != store.owner || (now !== messages && verdicts.keys.any { now.getOrNull(it.index) !== it })) {
                    verdicts.clear(); owner = store.owner; loaded = false; settled = false
                }
                // a stream that stopped leaves a log: what waited for frames is decided now
                if (streaming != source) { source = streaming; settled = false }
                if (settled && now === messages) return@collect
                messages = now
                val whole = streaming == LiveSource.NONE
                copies = withContext(Dispatchers.Default) {
                    settled = AutoDecode.decideCopies(store, verdicts, whole)
                    verdicts.filterValues { it }.keys
                }
                delay(COPIES_EVERY_MS)
            }
        }
    }
    /** Started at the end of construction, when everything it answers about exists, and only when turned on. */
    private val api = LocalApi(this, application, preferences)
    val session = SessionState(this, application, preferences)

    /** The log files the open data came from, and those merged onto its timeline after them, merge by merge; a session reopens both. */
    var logs: List<Uri> = emptyList(); private set
    var mergedLogs: List<List<Uri>> = emptyList(); private set

    /** Another log to compare with, summed up bit by bit, and the same summary of the open data. */
    var other by mutableStateOf<BitSummary?>(null); private set
    var mine by mutableStateOf<BitSummary?>(null); private set
    var otherName by mutableStateOf(""); private set

    private fun liveStarted() {
        dbc.dashKitLayout = live.source == LiveSource.DASHKIT
        logs = emptyList(); mergedLogs = emptyList(); nextPart = null; session.part = null
        reset(0, true, ChartView(0f, LIVE_WINDOW_SECONDS))
    }

    private fun reset(cursor: Int, follow: Boolean, view: ChartView) {
        trace.reset(cursor, follow)
        plot.view = view
        signals.reset()
        claudeFits = emptyList()
        // what the model was asked about, and said, was of the data before: a late answer must not name this data's fields
        claudeJob?.cancel(); claudeJob = null; asking = false
        asked.clear(); claudeNames = emptyMap(); claudeStatus = ""
        clearCompare()
    }

    /** Keeps a session's merges whose log isn't open (its main log didn't load): saved with it, tried again next time. */
    fun keepMerges(merges: List<List<Uri>>) { mergedLogs = mergedLogs + merges }

    /**
     * [then] runs once the logs are loaded and every part was reset for them; with false when a live stream (or anything
     * else that cleared the store) took the store first, and nothing of the load is shown.
     */
    fun openLogs(uris: List<Uri>, from: Long? = null, skip: Int = 0, then: (loaded: Boolean) -> Unit = {}) {
        if (uris.isEmpty() || busy) return
        keepReadable(uris)
        logs = uris; mergedLogs = emptyList(); session.part = from; session.partSkip = skip
        live.stop()
        // cleared here, on the main thread: a stream started later (a tap on Live, a remote start) clears it again and owns it,
        // and the load, writing only while it owns the store, stops
        val mine = synchronized(store) { store.clear(); store.dropOldest = false; store.owner }
        fun superseded() = store.owner != mine
        clearCompare()
        busy = true
        viewModelScope.launch {
            val problems = ArrayList<String>()
            val notes = ArrayList<Pair<Long, String>>()
            var stopped = false
            var atEnd = 0
            var dashKit = emptyList<Pair<String, Uri>>()
            withContext(Dispatchers.IO) {
                // the next part of a log too big to load at once: the frames before [from] are read past; Cancel stops the reading
                cancelling = false
                var read = 0L
                // [from] is a tick of the part before, which holds the first [skip] frames of that tick
                var skipping = skip
                val sink = FrameSink { time, bus, id, data, offset, length ->
                    read++
                    if (cancelling) false
                    else if (from != null && (time < from || (time < from + FrameStore.MICROS_PER_TICK && skipping-- > 0))) true
                    else store.ifOwner(mine) { val last = store.lastTime; store.frame(time, bus, id, data, offset, length).also { if (it) atEnd = if (store.lastTime == last) atEnd + 1 else 1 } } ?: false
                }
                // route segments in order: natural sort puts --2-- before --10--
                val picked = uris.map { context.displayName(it) to it }.sortedWith { a, b -> naturalCompare(a.first, b.first) }
                // a DashKit's log (no Autopilot side, bus 2) picked with the comma's is read after them, on the comma's numbering
                dashKit = if (picked.size < 2) emptyList() else picked.filter { !hasBus(it.second, 2) }.takeIf { it.size < picked.size }.orEmpty()
                val files = picked - dashKit.toSet()
                for ((index, file) in files.withIndex()) {
                    if (cancelling || superseded()) { stopped = true; break }
                    withContext(Dispatchers.Main) { if (!superseded()) status = "Reading ${file.first} (${index + 1}/${files.size})" }
                    val before = store.frameCount
                    read = 0L
                    try {
                        context.openDecompressed(file.second).use { LogReader.read(it, sink) { time, note -> if (from == null || time >= from) notes += time to note } }
                        if (cancelling) { stopped = true; break }
                        // in the next part a file may lie wholly before [from]: it has frames, just none kept
                        val empty = if (from == null) store.frameCount == before else read == 0L
                        if (empty) problems += "${file.first}: no CAN frames"
                    } catch (e: java.io.FileNotFoundException) {
                        // the usual case: a session's recording that the upload took off the phone once GitHub had it
                        if (!cancelling) problems += "${file.first}: no longer on the phone. A recording is removed once the upload " +
                            "has checked it on GitHub; open it from Download or get it from the recordings release."
                    } catch (e: Exception) {
                        // a reader stopped by Cancel may throw: that is no fault of the file
                        if (!cancelling) problems += "${file.first}: ${e.message ?: e.javaClass.simpleName}"
                    } catch (e: OutOfMemoryError) {
                        problems += "${file.first}: out of memory"
                    }
                    if (store.truncated) { problems += "memory limit reached, the rest was not loaded"; break }
                }
            }
            // a DashKit log goes with the first part only, and only where the comma logs leave room: read again with each
            // next part it would fill memory every time, and the part after would never come
            if (dashKit.isNotEmpty()) problems += when {
                from != null -> "DashKit log not added to this part: only the first part has it"
                stopped || superseded() -> "DashKit log not added: cancelled"
                store.truncated -> "DashKit log not added: the comma logs fill memory (open fewer of their segments with it)"
                else -> withContext(Dispatchers.IO) { runCatching { addDashKit(dashKit, mine) }.getOrElse { "DashKit log: ${it.message}" } }
            }
            // the stream has the store and the screen now: nothing of this load is shown
            if (superseded()) { busy = false; revision++; then(false); return@launch }
            if (stopped && !store.truncated) problems += "cancelled, the rest was not loaded"
            // after Cancel too the rest can be loaded as the next part: from the last frame kept, or from where this part began
            val end = if (store.frameCount > 0) store.originMicros + store.lastTime * FrameStore.MICROS_PER_TICK else from
            nextPart = if (store.truncated || stopped) end else null
            // a part that kept nothing starts the next one where it began itself
            nextSkip = if (store.frameCount > 0) atEnd else skip
            // a DashKit's log has no Autopilot side (bus 2): its buses are the DashKit's, and the DBCs take their buses for that
            if (store.frameCount > 0) dbc.dashKitLayout = store.messages.none { sourceBus(it.bus) == 2 }
            reset(store.firstTime, false, ChartView(seconds(store.firstTime), seconds(store.lastTime)))
            if (store.frameCount > 0) trace.markers += notes.map { Marker(((it.first - store.originMicros) / FrameStore.MICROS_PER_TICK).toInt(), it.second) }.sortedBy { it.time }
            status = "${store.frameCount} frames, ${store.messages.size} messages, ${"%.1f".format(store.lastTime / FrameStore.TICKS_PER_SECOND)} s" +
                if (problems.isEmpty()) "" else "\n" + problems.joinToString("\n")
            busy = false
            revision++
            then(true)
        }
    }

    /** Whether [bus] is in the first 50,000 frames of a log: enough to tell a comma's (party, vehicle, Autopilot side) from a DashKit's. Stops at the first frame on it. */
    private fun hasBus(uri: Uri, bus: Int): Boolean {
        var found = false
        var n = 0
        runCatching { context.openDecompressed(uri).use { LogReader.read(it, FrameSink { _, b, _, _, _, _ -> found = b == bus; !found && ++n < 50_000 }) } }
        return found
    }

    /**
     * Adds DashKit logs to comma logs already read: their clock matched on the frames both recorded (the vehicle bus), their
     * chassis bus put where a comma stream has it (3) and their sent frames on 131 / 132; their vehicle bus, which the comma
     * recorded too, is left out. Says how the clocks were matched.
     */
    private fun addDashKit(files: List<Pair<String, Uri>>, owner: Int): String {
        val other = FrameStore(maxOf(1, maxChunks - store.chunks.size))
        for ((_, uri) in files) context.openDecompressed(uri).use { LogReader.read(it, other) }
        if (other.frameCount == 0L) return "DashKit log: no CAN frames"
        if (other.truncated) return "DashKit log not added: too big to fit beside the comma logs (open fewer of their segments with it)"
        val matched = Align.offsetMicros(store, other)
        val shift = matched ?: if (Math.abs(store.originMicros - other.originMicros) < DAY_MICROS) 0L else store.originMicros - other.originMicros
        val vehicle = store.messages.any { it.bus == 1 }
        // a stream started meanwhile cleared the store and owns it
        store.ifOwner(owner) { store.merge(other, shift) { when (it) { 0 -> 3; 1 -> if (vehicle) -1 else 1; 128 -> 131; 129 -> 132; else -> it } } }
            ?: return "DashKit log not added: a live stream started"
        if (store.truncated) return "DashKit log partially added: memory limit reached (open fewer comma log segments)"
        return "DashKit log added: chassis as bus 3, " + if (matched != null) "clocks matched on shared frames (%+.3f s)".format(matched / 1e6) else "no shared frames, so its times are as recorded"
    }

    /** Empties the workspace: no data, no plots, no marks. */
    fun closeLogs() {
        live.stop()
        live.recorded = null
        store.clear()
        logs = emptyList(); mergedLogs = emptyList(); nextPart = null; session.part = null
        plot.keys.clear()
        reset(0, false, ChartView(0f, 1f))
        status = "Open a log or start a live stream"
        revision++
    }

    /** Lets the app read [uris] again after a restart, where the document's provider allows it. */
    private fun keepReadable(uris: List<Uri>) {
        for (uri in uris) runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    // ---- a second recording of the same drive, on the same timeline

    /**
     * Adds the frames of [uris] to the open data, in time order with it. Their clock is matched to the open data's by
     * the frames both recorded; their buses are numbered from [FrameStore.MERGED_BUS] up (then 2 × [FrameStore.MERGED_BUS], ...) so the
     * recordings stay apart, and are decoded like the bus they came from. A session's merge ([restoring]) that fails
     * keeps its place, so the merges after it keep their buses.
     */
    fun mergeLogs(uris: List<Uri>, restoring: Boolean = false, then: () -> Unit = {}) {
        if (live.source != LiveSource.NONE) { status = "Stop the live stream to add a log to it"; return }
        if (uris.isEmpty() || busy || store.frameCount == 0L) return
        keepReadable(uris)
        val mine = store.owner
        busy = true
        status = "Reading the log to merge"
        val busOffset = FrameStore.MERGED_BUS * (mergedLogs.size + 1)
        viewModelScope.launch {
            var cut = false
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // only what still fits in the open data's budget: the merge drops the rest anyway
                    val room = maxChunks - store.chunks.size
                    if (room <= 0) throw IOException("memory limit reached, no room for it")
                    val other = FrameStore(room)
                    for (uri in uris) context.openDecompressed(uri).use { LogReader.read(it, other) }
                    cut = other.truncated
                    if (other.frameCount == 0L) throw IOException("no CAN frames in it")
                    val matched = Align.offsetMicros(store, other)
                    // without frames in common: trust the two clocks if they are within a day, else line up the starts
                    val shift = matched ?: if (Math.abs(store.originMicros - other.originMicros) < DAY_MICROS) 0L else store.originMicros - other.originMicros
                    val added = other.frameCount
                    // a stream started meanwhile cleared the store and owns it
                    val moved = store.ifOwner(mine) { store.merge(other, shift) { it + busOffset } } ?: throw IOException("a live stream started")
                    Triple(moved, matched, added)
                }
            }
            result.onSuccess { (moved, matched, added) ->
                mergedLogs = mergedLogs + listOf(uris)
                // time 0 moved if the merged log starts earlier: everything noted in the old times moves along
                trace.cursor += moved
                trace.markA = trace.markA?.plus(moved); trace.markB = trace.markB?.plus(moved)
                for (i in trace.markers.indices) trace.markers[i] = Marker(trace.markers[i].time + moved, trace.markers[i].note)
                signals.reset()
                plot.view = ChartView(seconds(store.firstTime), seconds(store.lastTime))
                status = "$added frames merged as bus $busOffset and up. " +
                    (if (matched != null) "Clocks matched on shared frames: the merged log was moved by %+.3f s.".format(matched / 1e6) else "No shared frames to match the clocks on, so the times are as recorded.") +
                    if (store.truncated || cut) "\nMemory limit reached: the end is missing." else ""
            }.onFailure {
                // a stream that took the store keeps its own state and status
                if (store.owner == mine) {
                    if (restoring) mergedLogs = mergedLogs + listOf(uris)
                    status = "Merge: ${it.message ?: it.javaClass.simpleName}"
                }
            }
            busy = false
            revision++
            then()
        }
    }

    // ---- export

    /**
     * Writes the frames the Frames tab lists (all of them, or those its filter lets through, less the copies it hides),
     * optionally only between marks A and B.
     */
    fun exportFrames(uri: Uri, csv: Boolean, window: Boolean) {
        val typed = runCatching { Filter.compile(trace.filter, store.messages) { dbc.decoder(it.bus, it.id) } }.getOrNull()
        val filter = Filter.hiding(typed, hiddenCopies, NOT_A_COPY)
        val (from, to) = markWindow(window)
        // a candump log compressed and with the markers, as a recording is: what Open reads back
        export(uri, zstd = !csv) { out -> "${Export.frames(store, store.RowScan(filter).update(), from, to, csv, out, trace.markers.map { it.time to it.note })} frames saved" }
    }

    /** Writes the plotted signals' decoded values, optionally only between marks A and B. */
    fun exportSignals(uri: Uri, window: Boolean) {
        val keys = plot.keys.toList()
        val (from, to) = markWindow(window)
        export(uri) { out ->
            val found = keys.mapNotNull { key ->
                val message = messageOf(key) ?: return@mapNotNull null
                // as the Plots tab reads it: the DBC's, else a plotted or suggested one not saved yet
                val (decoder, signal) = signalOf(key) ?: return@mapNotNull null
                "${key.bus}:${hexId(key.id)}:${key.signal}" to Triple(message, decoder, signal)
            }
            // every signal in one pass over the frames
            val named = found.map { it.first }.zip(store.series(found.map { it.second }))
            Export.signals(named, seconds(from), seconds(to), out)
            "${named.size} signals saved"
        }
    }

    private fun markWindow(only: Boolean): Pair<Int, Int> {
        val a = trace.markA
        val b = trace.markB
        return if (only && a != null && b != null) minOf(a, b) to maxOf(a, b) else Int.MIN_VALUE to Int.MAX_VALUE
    }

    private fun export(uri: Uri, zstd: Boolean = false, write: (Appendable) -> String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("can't write there")
                    (if (zstd) com.github.luben.zstd.ZstdOutputStream(stream) else stream).bufferedWriter(Charsets.US_ASCII).use(write)
                }
            }
            status = result.getOrElse { "Not saved: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    /**
     * Signals in the open data whose name, or whose message's name or id ("575", "0x575"), contains [query],
     * with the message's name. Decoded ones, then Decode's suggestions not in a DBC yet.
     * [includePlotted]: the search omits signals already on a plot; the local API includes them so a read can see their layout.
     */
    fun signalsMatching(query: String, limit: Int, includePlotted: Boolean = false): List<Pair<PlotKey, String>> {
        val needle = query.trim().lowercase().removePrefix("0x")
        val found = ArrayList<Pair<PlotKey, String>>()
        if (needle.isEmpty()) return found
        for (message in store.messages) {
            // comma buses 128 and up are its own sent frames echoed back: copies that would double every hit
            if (message.sent) continue
            val decoder = dbc.decoder(message.bus, message.id) ?: continue
            val wholeMessage = needle in decoder.name.lowercase() || needle in hexId(message.id).lowercase()
            for (signal in decoder.signals) {
                if (!wholeMessage && needle !in signal.name.lowercase()) continue
                val key = PlotKey(message.bus, message.id, signal.name)
                if (includePlotted || key !in plot.keys) found += key to decoder.name
                if (found.size == limit) return found
            }
        }
        for (s in signals.autoResults) {
            if (s.message.sent || (needle !in s.signal.name.lowercase() && needle !in hexId(s.message.id).lowercase())) continue
            val key = PlotKey(s.message.bus, s.message.id, s.signal.name)
            if ((includePlotted || key !in plot.keys) && found.none { it.first == key }) found += key to "Decode's suggestion"
            if (found.size == limit) break
        }
        return found
    }

    /**
     * The message and signal [key] stands for: from the DBCs, else plotted unsaved, else one of Decode's suggestions
     * (a paged one with its message's selector). [saved]: whether it is the DBCs'.
     */
    /** A Decode suggestion as a DBC message of its own, with its message's page selector when it is paged: read only on its page. */
    private fun unsavedMessage(s: Suggestion): DbcMessage {
        val selector = if (s.signal.muxValue < 0) null else signals.selectorFor(s.message)?.takeIf { it.name != s.signal.name }
        return DbcMessage(s.message.id, "NEW_${hexId(s.message.id)}", s.message.data.size, listOfNotNull(selector, s.signal))
    }

    /** The store's message [key] names, or null when the log has none. */
    fun messageOf(key: PlotKey): FrameStore.Message? = store.messages.firstOrNull { it.bus == key.bus && it.id == key.id }

    fun signalOf(key: PlotKey): Triple<DbcMessage, Signal, Boolean>? {
        dbc.decoder(key.bus, key.id)?.let { d -> d.signals.firstOrNull { it.name == key.signal }?.let { return Triple(d, it, true) } }
        plot.unsaved[key]?.let { return Triple(it.first, it.second, false) }
        val s = signals.autoResults.firstOrNull { it.message.bus == key.bus && it.message.id == key.id && it.signal.name == key.signal } ?: return null
        return Triple(unsavedMessage(s), s.signal, false)
    }

    /**
     * Names for Decode's events (name and why), from [nameEvents], by the event's moment: a new decode can number the
     * events differently, and a later ask adds to them. And how asking went.
     */
    var claudeNames by mutableStateOf<Map<Int, Pair<String, String>>>(emptyMap()); private set
    var claudeStatus by mutableStateOf(""); private set
    private val secrets = SecretStore(preferences)

    /** The car the data is from ("Tesla Model Y"), told to the model; blank: not told. */
    var carName by mutableStateOf(preferences.getString("carName", "").orEmpty()); private set
    fun setCar(name: String) { carName = name.trim(); preferences.edit { putString("carName", carName) } }
    /** What the model is told first about the car, or nothing when [carName] is blank. */
    private val carLine: String get() = carName.takeIf { it.isNotBlank() }?.let { "Car: $it. " }.orEmpty()

    /**
     * Ordered naming fallback chain (Gemini / OpenRouter / Mistral / Claude / Grok / Custom).
     * Each entry's API key is encrypted in [secrets] as `namingKey:<id>`; the chain JSON has no secrets.
     * Migrates a pre-chain Claude/Grok key once (Claude first when it had a key).
     */
    var namingChain by mutableStateOf(loadNamingChain()); private set
    /** id → available-at epoch ms; in memory only (credits/auth cool until process restart). */
    private var namingCooldowns: Map<String, Long> = emptyMap()

    private fun loadNamingChain(): List<NamingEndpoint> {
        val stored = preferences.getString("namingChain", null)
        if (stored != null) return Naming.decodeChain(stored)
        // one-time migration from the single Claude/Grok settings
        val migrated = ArrayList<NamingEndpoint>()
        fun take(legacyKey: String, provider: NamingProvider, modelPref: String) {
            val key = secrets.get(legacyKey)
            if (key.isEmpty()) return
            val id = UUID.randomUUID().toString()
            val model = preferences.getString(modelPref, "").orEmpty()
            migrated += NamingEndpoint(id, provider, model)
            secrets.put(secretName(id), key)
            secrets.put(legacyKey, "")
        }
        take("claudeKey", NamingProvider.CLAUDE, "claudeModel")
        take("grokKey", NamingProvider.GROK, "grokModel")
        saveNamingChain(migrated)
        preferences.edit {
            remove("namingProvider"); remove("claudeModel"); remove("grokModel")
        }
        return migrated
    }

    private fun saveNamingChain(entries: List<NamingEndpoint>) {
        preferences.edit { putString("namingChain", Naming.encodeChain(entries)) }
    }

    private fun secretName(id: String) = "namingKey:$id"

    /** dashkitd's install token (the comma's /data/tools/dashkit-ota-token), encrypted like the API keys. */
    var commaInstallToken: String
        get() = secrets.get("commaInstallToken")
        set(value) { secrets.put("commaInstallToken", value.trim()) }

    fun entryKey(id: String): String = secrets.get(secretName(id))

    // ---- uploading recordings to GitHub ([Uploads])

    var uploadEnabled by mutableStateOf(Uploads.enabled(context)); private set
    /** Off: uploads stay on unmetered Wi-Fi. On: Wi-Fi is preferred, cellular is the fallback. */
    var uploadCellular by mutableStateOf(Uploads.allowCellular(context)); private set
    var uploadRepo by mutableStateOf(Uploads.repo(context)); private set
    /** Goes up when the token changes, for Settings to read [hasGitHubToken] again. */
    var uploadToken by mutableIntStateOf(0); private set
    val hasGitHubToken: Boolean get() = secrets.get(Uploads.TOKEN).isNotEmpty()

    fun enableUpload(on: Boolean) {
        uploadEnabled = on
        preferences.edit { putBoolean(Uploads.ENABLED, on) }
        if (on) Uploads.schedule(context, now = true) else Uploads.cancel(context)
    }

    fun allowCellularUpload(on: Boolean) {
        uploadCellular = on
        preferences.edit { putBoolean(Uploads.CELLULAR, on) }
        Uploads.reschedule(context)
    }

    /** Recording file size in MiB ([Uploads.splitMiB]); the next recording uses it. */
    var splitMiB by mutableIntStateOf(Uploads.splitMiB(context)); private set

    fun chooseSplit(mib: Int) {
        splitMiB = mib
        preferences.edit { putInt(Uploads.SPLIT, mib) }
    }

    fun changeUploadRepo(repo: String) {
        uploadRepo = repo.trim()
        preferences.edit { putString(Uploads.REPO, uploadRepo) }
    }

    fun setGitHubToken(token: String) {
        secrets.put(Uploads.TOKEN, token.trim())
        uploadToken++
        if (token.isNotBlank()) Uploads.schedule(context, now = true)
    }

    fun uploadNow() = Uploads.schedule(context, now = true)
    fun setEntryKey(id: String, value: String) { secrets.put(secretName(id), value.trim()) }

    fun addNamingEntry(provider: NamingProvider, model: String = "", baseUrl: String = "", key: String = ""): NamingEndpoint {
        val entry = NamingEndpoint(UUID.randomUUID().toString(), provider, model, baseUrl)
        namingChain = namingChain + entry
        saveNamingChain(namingChain)
        if (key.isNotBlank()) setEntryKey(entry.id, key)
        return entry
    }

    fun updateNamingEntry(id: String, model: String? = null, baseUrl: String? = null) {
        namingChain = namingChain.map { e ->
            if (e.id != id) e
            else e.copy(
                model = model ?: e.model,
                baseUrl = baseUrl ?: e.baseUrl,
            )
        }
        saveNamingChain(namingChain)
    }

    fun removeNamingEntry(id: String) {
        namingChain = namingChain.filterNot { it.id == id }
        saveNamingChain(namingChain)
        setEntryKey(id, "")
        namingCooldowns = namingCooldowns - id
    }

    fun moveNamingEntry(id: String, delta: Int) {
        val i = namingChain.indexOfFirst { it.id == id }
        if (i < 0) return
        val j = (i + delta).coerceIn(0, namingChain.lastIndex)
        if (i == j) return
        val list = namingChain.toMutableList()
        val item = list.removeAt(i)
        list.add(j, item)
        namingChain = list
        saveNamingChain(namingChain)
    }

    /** True when at least one chain entry has a key (and Custom has a base URL + model). */
    val hasNamingKey: Boolean get() = namingCredentials().isNotEmpty()

    /** Compatibility for the key dialog / long-press: first keyed entry, or empty. */
    var namingKey: String
        get() = namingChain.firstOrNull { entryKey(it.id).isNotEmpty() }?.let { entryKey(it.id) }.orEmpty()
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return
            val target = namingChain.firstOrNull { entryKey(it.id).isEmpty() } ?: namingChain.firstOrNull()
            if (target != null) setEntryKey(target.id, trimmed)
            else addNamingEntry(NamingProvider.GEMINI, key = trimmed)
        }

    val namingLabel: String
        get() = namingChain.firstOrNull { entryKey(it.id).isNotEmpty() }?.displayLabel() ?: "AI"
    val askingStatus: String get() = "Asking…"

    private fun namingCredentials(): List<NamingCredential> =
        namingChain.mapNotNull { e ->
            val key = entryKey(e.id)
            if (key.isEmpty()) return@mapNotNull null
            if (e.provider == NamingProvider.CUSTOM && e.resolvedBaseUrl().isBlank()) return@mapNotNull null
            if (e.resolvedModel().isEmpty()) return@mapNotNull null
            NamingCredential(e, key)
        }

    /** Runs the fallback chain; updates cooldowns; returns (jsonArray, statusNote). */
    private fun askNaming(system: String, report: String): Pair<String, String> {
        val entries = namingCredentials()
        if (entries.isEmpty()) throw IOException("no API key in the naming chain")
        val (outcome, cool) = Naming.askChain(entries, system, report, System.currentTimeMillis(), namingCooldowns)
        namingCooldowns = cool
        return outcome.array to outcome.statusNote()
    }


    // ---- remote start: another app (PocketPilot) starts and stops a live recording ([RemoteControlReceiver])

    /** Whether other apps may start and stop a live recording, with [remoteToken]. Off by default. */
    var remoteEnabled by mutableStateOf(preferences.getBoolean(REMOTE_ENABLED, false)); private set
    /** The token a start, stop or status broadcast must carry; made when remote start is first turned on. */
    var remoteToken by mutableStateOf(preferences.getString(REMOTE_TOKEN, "")!!); private set

    fun enableRemote(on: Boolean) {
        if (on && remoteToken.isEmpty()) newRemoteToken()
        remoteEnabled = on
        preferences.edit { putBoolean(REMOTE_ENABLED, on) }
    }

    fun newRemoteToken() {
        remoteToken = ApiAccess.newToken()
        preferences.edit { putString(REMOTE_TOKEN, remoteToken) }
    }

    /** The live stream as [RemoteControl] sees it; a source's name is its [LiveSource] name in lower case. */
    fun remoteState(): RemoteControl.State {
        val streaming = live.source != LiveSource.NONE
        // frames of a stream only: an open log's are not a recording's
        return RemoteControl.State(live.source.takeIf { streaming }?.name?.lowercase(), live.recording,
            if (streaming) store.frameCount else 0, live.flowing, live.recordingArmed)
    }

    // ---- the local API, for an assistant in Termux ([LocalApi])

    /** Whether the local API runs: off until turned on in Settings. */
    var apiEnabled by mutableStateOf(preferences.getBoolean(LocalApi.ENABLED, false)); private set
    /** Whether it may change things (rename, layout, name, plot, open), with the full token. */
    var apiWrites by mutableStateOf(api.writesAllowed); private set
    /** Goes up when the tokens are made new, for Settings to show them again. */
    var apiTokens by mutableIntStateOf(0); private set
    val apiReadToken: String get() = api.readToken
    val apiFullToken: String get() = api.fullToken

    fun enableApi(on: Boolean) {
        apiEnabled = on
        preferences.edit { putBoolean(LocalApi.ENABLED, on) }
        if (on) api.start() else api.disable()
    }

    fun allowApiWrites(on: Boolean) { apiWrites = on; api.allowWrites(on) }

    fun newApiTokens() { api.newTokens(); apiTokens++ }

    /**
     * Asks the selected model what each of [events] was and what each of its fields means; each field gets that meaning as its name (DBC
     * style) with value names, and fields it says are one are merged. Fields are found again by their bits: a decode may
     * have run meanwhile.
     */
    fun nameEvents(events: Map<Int, List<Suggestion>>) {
        if (!hasNamingKey || events.isEmpty() || asking) return
        asking = true
        claudeStatus = askingStatus
        claudeJob = viewModelScope.launch {
            claudeStatus = runCatching {
                val report = withContext(Dispatchers.Default) { eventReport(events) }
                val (array, note) = withContext(Dispatchers.IO) { askNaming(Naming.EVENTS, report) }
                val answers = JSONArray(array).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                claudeNames = claudeNames + answers.mapNotNull { a -> events[a.optInt("event")]?.get(0)?.at?.let { it to (a.optString("name") to a.optString("why")) } }
                var named = 0
                val namedKeys = HashSet<String>()
                for (answer in answers) {
                    val fields = events[answer.optInt("event")] ?: continue
                    fun field(label: String) = label.removePrefix("F").toIntOrNull()?.let { fields.getOrNull(it - 1) }
                        ?.let { f -> val wanted = signals.key(f); signals.autoResults.firstOrNull { signals.key(it) == wanted } }
                    val list = answer.optJSONArray("fields") ?: continue
                    // one name for several separate fields of a message says nothing about each (they'd only differ by bit number)
                    val shared = (0 until list.length()).map { list.getJSONObject(it) }.filter { (it.optJSONArray("same")?.length() ?: 0) == 0 }
                        .groupingBy { (field(it.optString("field"))?.message?.id ?: -1) to it.optString("name").lowercase() }.eachCount().filterValues { it > 1 }.keys
                    for (i in 0 until list.length()) {
                        val f = list.getJSONObject(i)
                        val name = f.optString("name")
                        val s = field(f.optString("field")) ?: continue
                        // a name with no letter or digit a DBC name can hold is no name
                        if (!Regex("[A-Za-z0-9]").containsMatchIn(name) || name == "unclear" || (s.message.id to name.lowercase()) in shared) continue
                        val values = f.optJSONObject("values")?.let { v -> v.keys().asSequence().mapNotNull { k -> k.toLongOrNull()?.let { it to v.getString(k) } }.toMap() }.orEmpty()
                        val same = f.optJSONArray("same")?.let { a -> (0 until a.length()).mapNotNull { field(a.getString(it)) } }.orEmpty()
                        namedKeys += signals.nameField(s, name, values, same)
                        named++
                    }
                }
                signals.capSharedStems(namedKeys)
                signals.capBursts(namedKeys)
                "$note named $named fields of ${events.size} events: check them on a plot before you add them"
            }.getOrElse {
                // stopped because other data was opened: [reset] cleared everything this was about
                if (it is kotlinx.coroutines.CancellationException) throw it
                // not answered: the next decode asks about them again
                asked -= events.values.map { fields -> fields.joinToString { f -> signals.key(f) } }
                "Naming: ${it.message ?: it.javaClass.simpleName}"
            }
            asking = false
        }
    }

    /** A request about events is under way: the next decode's events wait for its answer. */
    private var asking = false
    private var claudeJob: Job? = null

    /** Proposed fields for bits of a message no DBC field covers, from [fillBits]: listed to tick, in a DBC only by [addFits]. */
    var claudeFits by mutableStateOf<List<Suggestion>>(emptyList()); private set
    var fillStatus by mutableStateOf(""); private set
    var filling by mutableStateOf(false); private set

    /** Asks the selected model how [message]'s uncovered bits fill in. It is sent what [fillReport] sums up of this message, never the log. */
    fun fillBits(message: FrameStore.Message) {
        if (!hasNamingKey || filling) return
        filling = true
        fillStatus = askingStatus
        viewModelScope.launch {
            fillStatus = runCatching {
                val p = withContext(Dispatchers.Default) { store.payloads(message) }
                val report = withContext(Dispatchers.Default) { fillReport(message, p) }
                val (array, note) = withContext(Dispatchers.IO) { askNaming(Naming.FILL, report) }
                val answers = JSONArray(array).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                // other data was opened meanwhile: the answer is about frames that are gone
                if (store.messages.getOrNull(message.index) !== message) return@runCatching ""
                // read here, on the main thread: Decode's fields, with their spans, for bursts
                val selector = signals.selectorFor(message)
                val decoded = signals.spanned()
                val fits = withContext(Dispatchers.Default) { fits(message, answers, p, selector, decoded) }
                claudeFits = claudeFits.filter { it.message !== message } + fits
                if (fits.isEmpty()) "$note could tell no field" else "$note proposes ${fits.size} fields: check them on a plot, tick the ones to add"
            }.getOrElse { "Naming: ${it.message ?: it.javaClass.simpleName}" }
            filling = false
        }
    }

    /** Adds the ticked [fits] to the DBCs (one Undo) and takes them off the list. */
    fun addFits(fits: List<Suggestion>) {
        signals.accept(fits)
        claudeFits = claudeFits - fits.toSet()
    }

    /**
     * What the model is told about [message] (its DBC fields, each uncovered bit's flips and share of 1s, Decode's fields for it,
     * named signals elsewhere that change when those bits do, the markers with its payload then).
     */
    private fun fillReport(message: FrameStore.Message, p: FrameStore.Payloads): String {
        val decoder = dbc.decoder(message.bus, message.id)
        val known = decoder?.signals.orEmpty()
        val length = p.length
        val bits = length * 8
        // a paged field's bits are free on the other pages; flips are counted between frames of one page
        val covered = BooleanArray(bits).also { c -> for (s in known) if (s.muxValue < 0) for (b in s.bits) if (b < bits) c[b] = true }
        val mux = decoder?.multiplexor?.takeIf { it.fits(length) }
        val lastOfPage = HashMap<Long, Int>()
        val flips = IntArray(bits)
        val ones = IntArray(bits)
        // when the uncovered bits changed, a window apart at least: what other signals are checked against
        val moments = ArrayList<Int>()
        for (k in 0 until p.size) {
            val before = if (mux == null) k - 1 else lastOfPage.put(mux.raw(p.data, k * length), k) ?: -1
            var moved = false
            for (byte in 0 until length) {
                val v = p.data[k * length + byte].toInt() and 0xFF
                var set = v
                while (set != 0) { ones[byte * 8 + Integer.numberOfTrailingZeros(set)]++; set = set and (set - 1) }
                if (before < 0) continue
                var changed = v xor (p.data[before * length + byte].toInt() and 0xFF)
                while (changed != 0) {
                    val bit = byte * 8 + Integer.numberOfTrailingZeros(changed)
                    flips[bit]++
                    if (!covered[bit]) moved = true
                    changed = changed and (changed - 1)
                }
            }
            if (moved && (moments.isEmpty() || p.times[k] - moments.last() > FILL_SPAN)) moments += p.times[k]
        }
        val starts = IntArray(minOf(moments.size, FILL_MOMENTS)) { moments[(it.toLong() * moments.size / minOf(moments.size, FILL_MOMENTS)).toInt()] - FILL_SPAN / 2 }
        // named signals of other messages that changed in those windows and rarely otherwise: one pass over the log, counting those messages only
        val together = if (starts.size < 2) emptyList() else {
            val only = store.messages.let { all -> BooleanArray(all.size) { all[it] !== message && !all[it].sent && dbc.decoder(all[it].bus, all[it].id)?.signals.orEmpty().isNotEmpty() } }
            val (total, windows) = store.windowFlips(starts, FILL_SPAN, only)
            store.messages.flatMap { m ->
                val inWindows = windows.getOrNull(m.index)
                val all = total.getOrNull(m.index)
                if (m === message || m.sent || inWindows == null || all == null) return@flatMap emptyList()
                dbc.decoder(m.bus, m.id)?.signals.orEmpty().mapNotNull { s ->
                    val hits = inWindows.count { w -> w != null && s.bits.any { it < w.size && w[it] > 0 } }
                    val changes = s.bits.maxOf { if (it < all.size) all[it] else 0 }
                    val score = hits.toDouble() / (starts.size + changes - hits).coerceAtLeast(1)
                    if (hits >= 2 && score >= 0.2) Triple("bus ${m.bus} 0x${hexId(m.id)} ${s.name}", hits, changes) to score else null
                }
            }.sortedByDescending { it.second }.take(FILL_TOGETHER).map { it.first }
        }
        // every field the report describes, read in one pass
        val decoded = signals.autoResults.filter { it.message === message }
        val guessed = Analysis.guessFields(store, message, p).filter { g -> g.bits.none { it < bits && covered[it] } }
        val lines = signals.fieldLines((known + decoded.map { it.signal } + guessed).map { message to it })
        val report = buildString {
            append(carLine + "Message: bus ${message.bus} 0x${hexId(message.id)} ${decoder?.name.orEmpty()}, $length bytes, ${p.size} frames, ")
            append("%.1f Hz, %.0f s of log.\n".format(message.rate, seconds(store.lastTime - store.firstTime)))
            append("Its DBC fields (name start+size: values over the log | layout):\n")
            for ((i, s) in known.withIndex()) append("  ").append(lines[i]).append(" | ${if (s.littleEndian) "little" else "big"}-endian${if (s.signed) ", signed" else ""}${if (s.isMultiplexor) ", multiplexor" else ""}, factor ${s.factor}, offset ${s.offset}\n")
            if (known.isEmpty()) append("  none\n")
            append("Bits no unpaged DBC field covers (bit: flips over the log${if (mux != null) ", within each page" else ""}, share of frames it is 1):\n")
            for (bit in 0 until bits) if (!covered[bit]) append("  $bit: ${flips[bit]} flips, ${if (p.size == 0) 0 else ones[bit] * 100L / p.size}%\n")
            append("The heuristic decoder's fields for it (name start+size: values over the log | evidence):\n")
            for ((i, s) in decoded.withIndex()) append("  ").append(lines[known.size + i]).append(" | ${s.evidence}\n")
            for (i in guessed.indices) append("  field").append(lines[known.size + decoded.size + i]).append(" | grouped by how its bits flip\n")
            append("Documented signals elsewhere that change at the same moments as the uncovered bits (${starts.size} moments; in how many, changes over the log):\n")
            for ((name, hits, changes) in together) append("  $name: $hits, $changes\n")
            if (together.isEmpty()) append("  none\n")
            val marks = trace.markers.toList().take(FILL_MARKERS)
            if (marks.isNotEmpty()) append("Markers (seconds: note: this message's payload then, hex):\n")
            for (m in marks) {
                var k = java.util.Arrays.binarySearch(p.times, 0, p.size, m.time)
                if (k < 0) k = -k - 2
                append("  %.2f: ".format(seconds(m.time))).append(m.note).append(": ")
                append(if (k < 0) "no frame yet" else (0 until length).joinToString("") { "%02X".format(p.data[k * length + it]) }).append('\n')
            }
        }
        return report
    }

    /**
     * The model's [answers] as suggestions for [message]: inside the payload (either byte order), clear of the DBC's fields and of
     * each other on every page they share, unique DBC names; low confidence where they rest on few frames or flips,
     * or changed only once or only at the start or end of the log, or only in a burst among [decoded] (Decode's fields
     * and their spans); [selector] is the message's ([SignalState.selectorFor]).
     */
    private fun fits(message: FrameStore.Message, answers: List<JSONObject>, p: FrameStore.Payloads, selector: Signal?, decoded: List<Pair<Suggestion, IntArray?>>): List<Suggestion> {
        val decoder = dbc.decoder(message.bus, message.id)
        val placed = decoder?.signals.orEmpty().toMutableList()
        val names = placed.mapTo(HashSet()) { it.name }
        return answers.mapNotNull { o ->
            val words = o.optString("name")
            if (words == "unclear" || !Regex("[A-Za-z0-9]").containsMatchIn(words)) return@mapNotNull null
            val start = o.optInt("start", -1)
            val factor = o.optDouble("factor", 1.0).takeIf { it.isFinite() && it != 0.0 } ?: 1.0
            val offset = o.optDouble("offset", 0.0).takeIf { it.isFinite() } ?: 0.0
            val name = Fill.unique(signals.dbcName(message, words), start, names) ?: return@mapNotNull null
            // a page given for a message without a multiplexor, or out of its range, fails Fill.fits
            val signal = Signal(name, start, o.optInt("size", 0), !o.optBoolean("big_endian"), o.optBoolean("signed"), factor, offset, "", o.optInt("mux", -1), false)
            if (!Fill.fits(signal, p.length, placed)) return@mapNotNull null
            names += name
            placed += signal
            signal.valueNames = o.optJSONObject("values")?.let { v -> v.keys().asSequence().mapNotNull { k -> k.toLongOrNull()?.let { it to Fill.label(v.optString(k)) } }.filter { it.second.isNotEmpty() }.toMap() }.orEmpty()
            val mux = decoder?.multiplexor
            val few = Fill.few(p, signal, mux)
            val thin = Fill.caveats(p, signal, mux, store.firstTime, store.lastTime)
            val cap = minOf(if (few) Fill.LOW else 1.0, if (thin.isNotEmpty()) Fill.THIN else 1.0)
            Suggestion(message, signal, o.optString("reason").take(200) + (if (few) " Rests on few frames." else "") + thin.joinToString("") { " · $it" }, Fill.confidence(o.optDouble("confidence", 0.5), cap), decoder?.name)
        }.let { found ->
            val stems = Fill.sharedStem(found.map { it.signal.name })
            found.map { s -> if (s.signal.name in stems) s.sameNameCapped() else s }
        }.let { found ->
            // a burst (a shutdown, a wake-up) is looked for among these and Decode's fields, less those these replace
            if (found.isEmpty()) return@let found
            val others = decoded.filter { (a, _) -> a.message !== message || found.none { Fill.clash(it.signal, a.signal) } }.map { it.second }
            val mine = found.map { s -> if (selector == null || selector.fits(p.length)) Fill.changeSpan(p, s.signal, selector) else null }
            val bursts = Fill.bursts(mine + others)
            found.mapIndexed { i, s -> bursts[i]?.let { s.thinCapped(it.note(store.firstTime)) } ?: s }
        }
    }

    /** For each event of the last decode, by its number: the rarest named signal that changed with it ([namedAt]). */
    var eventHints by mutableStateOf<Map<Int, String?>>(emptyMap()); private set

    /** Events already sent to the model, by their fields' bits: a stream's next decode doesn't ask about them again. */
    private val asked = HashSet<String>()

    init {
        // after each decode, the events not asked about yet go to the selected model, when its key is set
        signals.afterDecode = {
            // what each event most likely was, worked out once per decode for the Decode screen
            eventHints = emptyMap()
            val events = signals.events().mapValues { it.value[0].at }.filterValues { it != null }
            if (events.isNotEmpty()) viewModelScope.launch {
                val numbers = events.keys.toList()
                val found = withContext(Dispatchers.Default) { numbers.zip(namedAt(IntArray(numbers.size) { events[numbers[it]]!! })).toMap() }
                if (signals.events().keys.containsAll(numbers)) eventHints = found
            }
            // a batch at a time (a long answer is cut off): the rest go with the next decode, or after the answer
            if (hasNamingKey && !asking) nameEvents(signals.events().filterValues { fields -> fields.joinToString { signals.key(it) } !in asked }
                .entries.take(CLAUDE_BATCH).associate { (number, fields) -> asked += fields.joinToString { signals.key(it) }; number to fields })
        }
    }

    /** Each event's moment, and every change over the whole log of its fields and of the rare named signals that changed with it. */
    private fun eventReport(events: Map<Int, List<Suggestion>>): String {
        val second = FrameStore.TICKS_PER_SECOND.toInt()
        val timed = events.entries.filter { it.value[0].at != null }
        val around = changedAround(IntArray(timed.size) { timed[it].value[0].at!! }, second).map { it.take(15) }
        // every signal the report shows, read in one pass: its value at the start and every change (12 told, all counted)
        val keys = LinkedHashSet<PlotKey>()
        val fieldKeys = HashSet<PlotKey>()
        for ((i, entry) in timed.withIndex()) {
            for (f in entry.value.take(CLAUDE_FIELDS)) PlotKey(f.message.bus, f.message.id, f.signal.name).let { keys += it; fieldKeys += it }
            for ((k, _) in around[i]) keys += k
        }
        val requests = ArrayList<Triple<FrameStore.Message, DbcMessage, Signal>>()
        val index = HashMap<PlotKey, Int>()
        // how each undocumented field moves: one of a few states is marked, for the model to name each value
        val steps = ArrayList<Fill.Steps?>()
        for (key in keys) {
            val (decoder, signal) = signalOf(key) ?: continue
            val message = messageOf(key) ?: continue
            index[key] = requests.size
            requests += Triple(message, decoder, signal)
            steps += if (key in fieldKeys) Fill.Steps(signal.size) else null
        }
        val count = IntArray(requests.size)
        val first = FloatArray(requests.size)
        val previous = FloatArray(requests.size)
        val moves = IntArray(requests.size)
        val told = Array(requests.size) { StringBuilder() }
        val signalFor = requests.map { it.third }
        fun v(signal: Signal, x: Float) = signal.valueNames[x.toLong()] ?: "%g".format(x)
        store.values(requests) { r, time, value ->
            val x = value.toFloat()
            steps[r]?.let { val signal = signalFor[r]; it.add(Math.round((value - signal.offset) / signal.factor)) }
            if (count[r] == 0) first[r] = x
            else if (x != previous[r]) {
                if (moves[r] < 12) told[r].append(", %.1f s -> %s".format(time / FrameStore.TICKS_PER_SECOND.toFloat(), v(signalFor[r], x)))
                moves[r]++
            }
            previous[r] = x
            count[r]++
        }
        fun changes(key: PlotKey): String? {
            val r = index[key] ?: return null
            if (count[r] == 0) return null
            val (message, decoder, signal) = requests[r]
            return "bus ${message.bus} 0x${hexId(message.id)} ${decoder.name} bits ${signal.start}+${signal.size}: starts ${v(signal, first[r])}" + told[r] +
                if (moves[r] > 12) " (${moves[r]} changes in all)" else ""
        }
        return buildString {
            append(carLine + "Times in seconds from the log's start (%.0f s long); each line: the value at the start, then every change.\n".format(seconds(store.lastTime)))
            for ((i, entry) in timed.withIndex()) {
                val (number, fields) = entry
                val at = fields[0].at!!
                append("\nEvent $number at %.2f s%s\nIts undocumented fields:\n".format(seconds(at), store.clock(at)?.let { " ($it)" }.orEmpty()))
                fields.take(CLAUDE_FIELDS).forEachIndexed { k, f ->
                    val key = PlotKey(f.message.bus, f.message.id, f.signal.name)
                    val enum = index[key]?.let { steps[it] }?.takeIf { it.enum }?.let { " (enum, ${it.count} values: name each)" }.orEmpty()
                    changes(key)?.let { append("  F${k + 1} $it$enum\n") }
                }
                append("Documented signals that changed within a second of it, and rarely otherwise:\n")
                for ((k, _) in around[i]) changes(k)?.let { append("  ${k.signal} $it\n") }
            }
        }
    }

    /**
     * For each moment in [times], what [changedSignals] gives for [half] before to [half] after it: the rare named
     * signals that changed then, the rarest first. All of them in one pass over the log, counting the named messages only.
     */
    private fun changedAround(times: IntArray, half: Int): List<List<Pair<PlotKey, Int>>> {
        if (times.isEmpty()) return emptyList()
        val messages = store.messages
        val decoders = Array(messages.size) { m -> if (messages[m].sent) null else dbc.decoder(messages[m].bus, messages[m].id)?.takeIf { it.signals.isNotEmpty() } }
        val starts = times.map { it - half }.distinct().sorted().toIntArray()
        val (total, windows) = store.windowFlips(starts, 2 * half, BooleanArray(messages.size) { decoders[it] != null })
        return times.map { at ->
            val w = starts.binarySearch(at - half)
            messages.indices.flatMap { m ->
                val decoder = decoders[m]
                val all = total.getOrNull(m)
                val inside = windows.getOrNull(m)?.get(w)
                if (decoder == null || all == null || inside == null) return@flatMap emptyList()
                decoder.signals.mapNotNull { s ->
                    val changes = s.bits.sumOf { if (it < all.size) all[it] else 0 }
                    val moved = s.bits.any { it < inside.size && inside[it] > 0 }
                    if (moved && changes * 20 < messages[m].count) PlotKey(messages[m].bus, messages[m].id, s.name) to changes else null
                }
            }.sortedBy { it.second }
        }
    }

    /** Plots [key]: a DBC signal, or one of Decode's suggestions (kept with its message until it is in a DBC). False when neither has it. */
    fun plot(key: PlotKey): Boolean {
        if (key in plot.keys) return true
        val (message, signal, saved) = signalOf(key) ?: return false
        if (!saved) plot.unsaved[key] = message to signal
        plot.keys += key
        return true
    }

    /**
     * For each moment in [times] (ascending), the rarest named signal (openpilot's bus 8 among them) that changed within
     * half a second of it, or null: what an event most likely was. One pass for all of them.
     */
    fun namedAt(times: IntArray): List<String?> {
        val half = FrameStore.TICKS_PER_SECOND.toInt() / 2
        val only = store.messages.let { all -> BooleanArray(all.size) { !all[it].sent && dbc.decoder(all[it].bus, all[it].id)?.signals.orEmpty().isNotEmpty() } }
        val (total, windows) = store.windowFlips(IntArray(times.size) { times[it] - half }, 2 * half, only)
        val best = arrayOfNulls<Pair<String, Int>>(times.size)
        for (message in store.messages) {
            if (message.sent) continue
            val inWindows = windows.getOrNull(message.index) ?: continue
            val all = total.getOrNull(message.index) ?: continue
            for (s in dbc.decoder(message.bus, message.id)?.signals ?: continue) {
                val changes = s.bits.sumOf { if (it < all.size) all[it] else 0 }
                if (changes == 0 || changes * 20 >= message.count) continue
                for (w in times.indices) {
                    val counts = inWindows[w] ?: continue
                    if (s.bits.any { it < counts.size && counts[it] > 0 } && changes < (best[w]?.second ?: Int.MAX_VALUE)) best[w] = s.name to changes
                }
            }
        }
        return best.map { it?.first }
    }

    /**
     * The named signals (openpilot's bus 8 among them) that changed between [from] and [to], with how often they
     * changed in the whole log: only rare ones (a door, a gear; not a speed or a counter), the rarest first. One pass.
     */
    fun changedSignals(from: Int, to: Int): List<Pair<PlotKey, Int>> =
        store.bitActivity(from, to).filterNotNull().flatMap { a ->
            val decoder = if (a.message.sent) null else dbc.decoder(a.message.bus, a.message.id)
            decoder?.signals.orEmpty().mapNotNull { s ->
                val changes = s.bits.sumOf { if (it < a.inside.size) a.outside[it] + a.inside[it] else 0 }
                val moved = s.bits.any { it < a.inside.size && a.inside[it] > 0 }
                if (moved && changes * 20 < a.message.count) PlotKey(a.message.bus, a.message.id, s.name) to changes else null
            }
        }.sortedBy { it.second }

    /**
     * A plot list pasted into a search, as an assistant writes one or as a CSV export names its columns:
     * `bus:id:signal` (id in hex) is a signal to plot, `@37.4` or `@37.4=note` a moment (seconds) to mark.
     * Null when [text] holds neither.
     */
    fun plotList(text: String): Pair<List<PlotKey>, List<Marker>>? {
        val keys = PLOT_ITEM.findAll(text).map { PlotKey(it.groupValues[1].toInt(), it.groupValues[2].toLong(16).toInt() and 0x1FFFFFFF, it.groupValues[3]) }.distinct().toList()
        val marks = MARK_ITEM.findAll(text).map { Marker(ticks(it.groupValues[1].toFloat()), it.groupValues[2].ifEmpty { "Check" }) }.toList()
        return if (keys.isEmpty() && marks.isEmpty()) null else keys to marks
    }

    /** Plots and marks a [plotList]; says what wasn't in the open data. */
    fun applyPlotList(list: Pair<List<PlotKey>, List<Marker>>) {
        val missing = list.first.filterNot(::plot)
        val new = list.second.filter { m -> trace.markers.none { it.time == m.time } }
        trace.markers += new
        trace.markers.sortBy { it.time }
        status = "Plotted ${list.first.size - missing.size} signals, marked ${new.size} moments" +
            if (missing.isEmpty()) "" else "; not in this log or its DBCs: " + missing.joinToString { it.signal }
    }

    /**
     * Plots the fields of an event (Decode's suggestions, not in a DBC yet) in place of what was plotted, around its
     * moment, with the cursor on it; then the named signals that changed within a second of it (openpilot's bus 8
     * among them), which say what the event was. Only ones that change rarely: a door or a gear, not a speed or a
     * counter, which change at any moment. The rarest first, at most [EVENT_NAMED].
     */
    fun plotEvent(fields: List<Suggestion>) {
        val at = fields.firstOrNull()?.at ?: return
        plot.keys.clear()
        plot.unsaved.clear()
        for (s in fields) {
            val key = PlotKey(s.message.bus, s.message.id, s.signal.name)
            plot.unsaved[key] = unsavedMessage(s) to s.signal
            plot.keys += key
        }
        trace.cursor = at
        trace.followLive = false
        plot.view.show(seconds(at) - 10, seconds(at) + 10)
        val second = FrameStore.TICKS_PER_SECOND.toInt()
        viewModelScope.launch {
            val named = withContext(Dispatchers.Default) { changedSignals(at - second, at + second).take(EVENT_NAMED).map { it.first } }
            if (trace.cursor == at) plot.keys += named.filter { it !in plot.keys }
        }
    }

    // left by the camera screen reader ("Read the screen"), which was removed
    init { preferences.edit { remove("readingName") } }

    /** The steps of the user's own guided test, a line each. */
    var customTest: String = preferences.getString("customTest", "")!!
        set(value) { field = value; preferences.edit { putString("customTest", value) } }

    // ---- markers: in the trace, and in the recording when there is one

    /**
     * [atCursor]: the user's own marker, where the cursor is. Automatic ones (guided-test steps) mark
     * the newest frame while a stream runs, also when the user moved the cursor away from it.
     */
    fun beginMarker(atCursor: Boolean = false) =
        PendingMarker(if (atCursor || live.source == LiveSource.NONE) trace.cursorNow else store.lastTime, live.now())

    /** Notes of the last markers, newest first: one tap repeats a step of an in-car test ("passenger in"). */
    var recentNotes by mutableStateOf(preferences.getString("recentNotes", "")!!.split('\n').filter { it.isNotEmpty() })
        private set

    /** [remember]: offer the note again as a chip; a guided test's notes would push the user's own out. */
    fun addMarker(pending: PendingMarker, note: String, remember: Boolean = true) {
        // the numbered default says nothing worth repeating
        if (remember && !note.matches(Regex("Marker \\d+"))) {
            // of a reading ("range=312") the name is offered again, to be completed with the next value
            val again = AutoDecode.READING.find(note)?.let { it.groupValues[1] + "=" } ?: note
            recentNotes = (listOf(again) + (recentNotes - again)).take(8)
            preferences.edit { putString("recentNotes", recentNotes.joinToString("\n")) }
        }
        trace.markers += Marker(pending.time, note)
        trace.markers.sortBy { it.time }
        if (pending.fileMicros != null) live.mark(pending.fileMicros, note)
    }

    // ---- comparing with another log

    /** Reads [uris] only to count, per message, how often each bit was set; the frames themselves are not kept. */
    fun openCompare(uris: List<Uri>) {
        if (uris.isEmpty() || busy) return
        busy = true
        viewModelScope.launch {
            val name = context.displayName(uris[0]) + if (uris.size > 1) " +${uris.size - 1}" else ""
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val theirs = BitSummary()
                    for (uri in uris) context.openDecompressed(uri).use { LogReader.read(it, theirs) }
                    theirs to BitSummary().also { store.replay(it) }
                }
            }
            result.onSuccess { other = it.first; mine = it.second; otherName = name; status = "Comparing with $name" }
                .onFailure { status = "Compare: ${it.message ?: it.javaClass.simpleName}" }
            busy = false
        }
    }

    fun clearCompare() { other = null; mine = null; otherName = "" }

    // Never called now that the model lives as long as the process ([CanLensApp]); kept for a model made in a test.
    override fun onCleared() { tx.close(); guided.close(); live.stop(); api.stop(); session.close() }

    init {
        session.restore()
        // recordings left from before (a crash, no network when the last one ended)
        Uploads.schedule(context)
        // last: a request may come in at once, and reads everything above
        if (apiEnabled) api.start()
    }

    companion object {
        const val REMOTE_ENABLED = "remoteEnabled"
        const val REMOTE_TOKEN = "remoteToken"
        /** The Frames tab's term, and the saved frames', for leaving out [hiddenCopies]. */
        const val NOT_A_COPY = "not a copy"
        private val PLOT_ITEM = Regex("""\b(\d{1,3}):(?:0x)?([0-9A-Fa-f]{1,8}):([A-Za-z_]\w*)""")
        private val MARK_ITEM = Regex("""@(\d+(?:\.\d+)?)(?:=([^\s,;]+))?""")
        /** Events asked about in one request, and fields shown of each: the model's answer has to fit. */
        private const val CLAUDE_BATCH = 8
        private const val CLAUDE_FIELDS = 20
        /** How often [copies] is worked out at most. */
        private const val COPIES_EVERY_MS = 3_000L
        /** Filling in a message's bits: the window around a change, how many changes are checked, signals and markers listed. */
        private val FILL_SPAN = (FrameStore.TICKS_PER_SECOND / 4).toInt()
        private const val FILL_MOMENTS = 200
        private const val FILL_TOGETHER = 12
        private const val FILL_MARKERS = 30
        /** Named signals an event's plot adds next to its fields. */
        private const val EVENT_NAMED = 12
        private const val DAY_MICROS = 86_400_000_000L

        /** Compares names with their numbers as numbers. */
        fun naturalCompare(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                if (a[i].isDigit() && b[j].isDigit()) {
                    var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                    var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                    val x = a.substring(i, ei).trimStart('0'); val y = b.substring(j, ej).trimStart('0')
                    val c = if (x.length != y.length) x.length - y.length else x.compareTo(y)
                    if (c != 0) return c
                    i = ei; j = ej
                } else {
                    if (a[i] != b[j]) return a[i] - b[j]
                    i++; j++
                }
            }
            return (a.length - i) - (b.length - j)
        }
    }
}
