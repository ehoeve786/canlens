package com.ehoeve.canlens

import android.content.ContentUris
import androidx.core.content.edit
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.ehoeve.canlens.core.ApiAccess
import com.ehoeve.canlens.core.RemoteControl
import com.ehoeve.canlens.core.ApiLogPath
import com.ehoeve.canlens.core.LinkLog
import com.ehoeve.canlens.core.Signal
import com.ehoeve.canlens.core.SignalLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import android.net.Uri
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * What is open in CANLens, for an assistant working through the owner's own Termux (PocketPilot's termux_run):
 * HTTP on the loopback address, which on Android is [::1]:[PORT] (IPv6), nothing reachable from the network. Off until
 * turned on in Settings. Two tokens (an app can't reach another's Unix socket, so a token stands in for who asks):
 * the read token, in `Download/CANLens/api-token.txt`, only looks; the full token may also change things ([ApiAccess.WRITES]:
 * rename, layout, name, plot, open), only while Settings allows changes, and only then is it written to `Download/CANLens/api-token-write.txt`.
 * Apps that may read all of Downloads can read both files, so changes stay off unless wanted; Settings makes new tokens.
 * With curl:
 * `curl -s "http://[::1]:62403/status?t=$(cat /sdcard/Download/CANLens/api-token.txt)"`.
 * GET only; JSON back; times in seconds of the timeline.
 *
 * - /status: frames, messages, span, source, cursor, markers, what is plotted
 * - /messages?q=: messages whose id or DBC name holds q, with their rates
 * - /signals?q=: signals (DBC ones, then Decode's suggestions, plotted ones included) whose name, message name or id holds q,
 *   each with start, length, order (intel or motorola), signed, factor and offset. key=bus:id:signal reads that one.
 * - /values?keys=bus:id:signal,…&from=&to=: each signal's value at the start and at every change (2000 at most)
 * - /changed?from=&to=: the rarely-changing named signals that changed in that stretch, rarest first
 * - /stats: the comma's and the DashKit's stats and latest log lines, when streaming from them
 * - /list?q=: log files under Download/CANLens the app can see (MediaStore; also the folder tree when All files access is on)
 * - /ble: the DashKit Bluetooth link's last 50 steps, oldest first ({t: epoch ms, time: HH:mm:ss.SSS, step}),
 *   whether a DashKit link is up (linked) and what the Send sheet last said about connecting (state)
 *
 * With the full token (`t=$(cat /sdcard/Download/CANLens/api-token-write.txt)`):
 * - /plot?list=: a plot list (`bus:id:signal`, `@seconds=note`), plotted and marked on the screen
 * - /rename?key=bus:id:signal&name=VCSEC_driverPresent[&values=1:IN,0:OUT]: renames one signal, a DBC's or one of
 *   Decode's suggestions, with value names if given; /rename?message=bus:id&name=UNK_26D renames a message
 * - /layout?key=bus:id:signal[&start=][&length= or size=][&order=intel|motorola][&signed=1|0][&factor=][&offset=]:
 *   changes that signal in the DBC the app has loaded (the same write as a rename, history included). A field left
 *   out stays. order also accepts endian= or byteOrder= (little/le/1, big/be/0). An invalid layout is an error and
 *   is not written. The response is the layout /signals will return for that key.
 * - /name?event=1&name=driver out: names an event's fields as the DBCs do (VCFRONT_driverOut), as its chip in Decode does
 * - /open?path=: opens one log (or every log under a folder) under Download/CANLens; paths=a,b opens several. Waits until loaded.
 */
class LocalApi(private val model: AppModel, private val context: Context, private val preferences: android.content.SharedPreferences) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var stopped = true
    /** Counts the starts: a thread of an earlier start (turned off and on again while it waited for the port) gives up. */
    @Volatile private var run = 0
    private var workers: ExecutorService? = null
    private val main = Handler(Looper.getMainLooper())

    /** The token that may also change things, and the one that only looks. */
    @Volatile var fullToken = ""; private set
    @Volatile var readToken = ""; private set

    init {
        val full = preferences.getString(FULL_TOKEN, null)
        val read = preferences.getString(READ_TOKEN, null)
        // before there was a read token the full one was in Downloads for any app with access to it: not that one again
        if (full == null || read == null) newTokens(publish = false) else { fullToken = full; readToken = read }
    }

    /** Whether changes ([ApiAccess.WRITES]) are allowed through the API, with the full token. */
    val writesAllowed: Boolean get() = preferences.getBoolean(ALLOW_WRITES, false)

    /** Starts answering, if not already. */
    @Synchronized
    fun start() {
        if (!stopped) return
        stopped = false
        val mine = ++run
        val pool = Executors.newFixedThreadPool(WORKERS) { r -> Thread(r, "canlens-api-request").apply { isDaemon = true } }
        workers = pool
        thread(isDaemon = true, name = "canlens-api") {
            // the screen's model of a reopened app starts before the old one lets the port go: tried again until it does
            var bound: ServerSocket? = null
            while (bound == null && !stopped && run == mine) bound = runCatching { ServerSocket(PORT, 8, InetAddress.getLoopbackAddress()) }.getOrElse { Thread.sleep(1000); null }
            val server = bound ?: return@thread
            synchronized(this) {
                if (stopped || run != mine) { server.close(); return@thread }
                this.server = server
            }
            runCatching { publishTokens() }
            while (true) {
                val socket = try { server.accept() } catch (e: IOException) { return@thread }
                // a client that says nothing holds one worker for [TIMEOUT_MS], not the whole API
                try { pool.execute { serve(socket) } } catch (e: Exception) { runCatching { socket.close() } }
            }
        }
    }

    private fun serve(socket: Socket) {
        runCatching {
            socket.use {
                it.soTimeout = TIMEOUT_MS
                val (code, body) = try {
                    val target = requestLine(it.inputStream)
                    val given = Regex("[?&]t=([0-9a-f]+)").find(target)?.groupValues?.get(1).orEmpty()
                    val refusal = ApiAccess.refusal(target.substringBefore('?'), ApiAccess.level(given, fullToken, readToken), writesAllowed)
                    if (refusal != null) 403 to JSONObject().put("error", refusal).toString()
                    else 200 to answer(target)
                } catch (e: Exception) {
                    400 to JSONObject().put("error", e.message ?: e.javaClass.simpleName).toString()
                }
                val bytes = body.toByteArray()
                it.outputStream.write("HTTP/1.0 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
                it.outputStream.flush()
            }
        }
    }

    /** Frees the port for the next model (the app reopened), or when the API is turned off. */
    @Synchronized
    fun stop() {
        stopped = true
        runCatching { server?.close() }
        server = null
        workers?.shutdownNow(); workers = null
    }

    /** Turned off in Settings: stops, and takes both token files out of Downloads. */
    fun disable() {
        stop()
        thread(name = "canlens-api-files") { runCatching { unpublish(READ_FILE); unpublish(WRITE_FILE) } }
    }

    /** Allows changes or not; the full token's file is written or taken away to match. */
    fun allowWrites(on: Boolean) {
        preferences.edit { putBoolean(ALLOW_WRITES, on) }
        if (!stopped) thread(name = "canlens-api-files") { runCatching { publishTokens() } }
    }

    /** New tokens for both: whoever had the old ones has nothing. [publish]: into Downloads, while the API runs. */
    fun newTokens(publish: Boolean = true) {
        fullToken = ApiAccess.newToken()
        readToken = ApiAccess.newToken()
        preferences.edit { putString(FULL_TOKEN, fullToken); putString(READ_TOKEN, readToken) }
        if (publish && !stopped) thread(name = "canlens-api-files") { runCatching { publishTokens() } }
    }

    /** The read token always, the full token only while changes are allowed (else its file goes). */
    private fun publishTokens() {
        publish(READ_FILE, readToken)
        if (writesAllowed) publish(WRITE_FILE, fullToken) else unpublish(WRITE_FILE)
    }

    private fun find(name: String) = context.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID),
        "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ?", arrayOf(FOLDER, name), null)
        ?.use { if (it.moveToFirst()) ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it.getLong(0)) else null }

    /** Writes [text] to `Download/CANLens/<name>`, over the app's own copy when it has one. */
    private fun publish(name: String, text: String) {
        val resolver = context.contentResolver
        val existing = find(name)
        val uri = existing ?: resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain"); put(MediaStore.Downloads.RELATIVE_PATH, FOLDER)
        }) ?: return
        // an earlier install's file isn't this one's to write over, and MediaStore names the new one "api-token (1).txt"
        if (existing == null && context.displayName(uri) != name) {
            resolver.delete(uri, null, null)
            main.post { model.status = "Delete Download/CANLens/$name (an earlier install's) and reopen CANLens: the API's new token can't be written over it" }
            return
        }
        resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
    }

    /** Takes the app's own `Download/CANLens/<name>` away, if it is there. */
    private fun unpublish(name: String) {
        val uri = find(name) ?: return
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    /** The request's target ("/values?keys=…"), from its first line, 8 KB at most. */
    private fun requestLine(input: java.io.InputStream): String {
        val line = StringBuilder()
        while (line.length < 8192) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) line.append(c.toChar())
        }
        val parts = line.split(' ')
        if (parts.size < 2 || parts[0] != "GET") throw IOException("GET only")
        return parts[1]
    }

    private fun answer(target: String): String {
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { '=' in it }
            .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
        val store = model.store
        fun time(name: String, default: Int) = query[name]?.toFloat()?.let(::ticks) ?: default
        fun key(k: PlotKey) = "${k.bus}:${hexId(k.id)}:${k.signal}"
        return when (path) {
            "/status" -> JSONObject()
                .put("frames", store.frameCount).put("messages", store.messages.size)
                .put("start", seconds(store.firstTime)).put("end", seconds(store.lastTime))
                .put("source", model.live.source.name).put("cursor", seconds(model.trace.cursorNow))
                // the time of day of timeline 0 (ms since 1970), when the data has a clock: any time t is this + t s
                .put("clockAtZeroMs", store.wallMicros(0)?.div(1000) ?: JSONObject.NULL)
                .put("markers", JSONArray(model.trace.markers.map { JSONObject().put("t", seconds(it.time)).put("note", it.note) }))
                .put("plotted", JSONArray(model.plot.keys.map(::key)))
            "/messages" -> {
                val q = query["q"].orEmpty().lowercase().removePrefix("0x")
                JSONArray(store.messages.mapNotNull { m ->
                    val name = model.dbc.decoder(m.bus, m.id)?.name
                    if (q.isNotEmpty() && q !in hexId(m.id).lowercase() && name?.lowercase()?.contains(q) != true) null
                    else JSONObject().put("key", "${m.bus}:${hexId(m.id)}").put("name", name ?: JSONObject.NULL).put("frames", m.count).put("hz", "%.1f".format(m.rate))
                }.take(LIMIT))
            }
            "/signals" -> signals(query, ::key)
            "/values" -> {
                val from = time("from", Int.MIN_VALUE)
                val to = time("to", Int.MAX_VALUE)
                val out = JSONObject()
                for (k in model.plotList(query["keys"].orEmpty())?.first.orEmpty()) {
                    val (decoder, signal) = model.signalOf(k) ?: run { out.put(key(k), JSONObject.NULL); null } ?: continue
                    val message = model.messageOf(k) ?: continue
                    val series = store.series(message, decoder, signal, from, to)
                    val points = JSONArray()
                    for (i in 0 until series.size) {
                        if (i > 0 && series.values[i] == series.values[i - 1]) continue
                        if (points.length() == POINTS) break
                        points.put(JSONArray().put(series.times[i]).put(series.values[i]))
                    }
                    out.put(key(k), JSONObject().put("unit", signal.unit).put("names", JSONObject(signal.valueNames.mapKeys { it.key.toString() }))
                        .put("gaps", JSONArray(series.gaps.toList())).put("changes", points))
                }
                out.toString()
            }
            "/changed" -> JSONArray(model.changedSignals(time("from", Int.MIN_VALUE), time("to", Int.MAX_VALUE)).take(LIMIT)
                .map { (k, changes) -> JSONObject().put("key", key(k)).put("changesInLog", changes) })
            "/plot" -> {
                val list = model.plotList(query["list"].orEmpty()) ?: throw IOException("no bus:id:signal or @seconds in list")
                runBlocking(Dispatchers.Main) { model.applyPlotList(list) }
                JSONObject().put("status", model.status)
            }
            "/name" -> {
                val number = query["event"]?.toIntOrNull() ?: throw IOException("event=<number> wanted")
                val count = model.signals.autoResults.count { it.signal.name.startsWith("E${number}_") }
                if (count == 0) throw IOException("no event E$number among Decode's suggestions")
                runBlocking(Dispatchers.Main) { model.signals.nameEvent(number, query["name"].orEmpty()) }
                JSONObject().put("named", count)
            }
            "/rename" -> {
                query["message"]?.let { m ->
                    val name = query["name"].orEmpty()
                    if (!Regex("[A-Za-z_]\\w*").matches(name)) throw IOException("name: letters, digits and _, not starting with a digit")
                    val message = store.messages.firstOrNull { "${it.bus}:${hexId(it.id)}".equals(m, true) } ?: throw IOException("$m: message not in the open data")
                    runBlocking(Dispatchers.Main) { model.dbc.renameMessage(message, name) }
                    return JSONObject().put("renamed", "$m $name").toString()
                }
                val k = model.plotList(query["key"].orEmpty())?.first?.singleOrNull() ?: throw IOException("key=bus:id:signal wanted")
                val name = query["name"].orEmpty()
                if (!Regex("[A-Za-z_]\\w*").matches(name)) throw IOException("name: letters, digits and _, not starting with a digit")
                val message = model.messageOf(k) ?: throw IOException("${key(k)}: message not in the open data")
                val (_, signal, saved) = model.signalOf(k) ?: throw IOException("${key(k)}: no such signal")
                val values = query["values"]?.split(',')?.mapNotNull { v -> v.substringBefore(':').trim().toLongOrNull()?.let { it to v.substringAfter(':').trim() } }?.toMap()
                val renamed = signal.renamed(name).also { s -> if (values != null) s.valueNames = values }
                val suggestion = if (saved) null else model.signals.autoResults.firstOrNull { it.message === message && it.signal.name == k.signal }
                    ?: throw IOException("${key(k)}: not a DBC signal or one of Decode's suggestions")
                runBlocking(Dispatchers.Main) { if (suggestion == null) model.dbc.saveSignal(message, renamed, k.signal) else model.signals.rename(suggestion, renamed) }
                JSONObject().put("renamed", key(PlotKey(k.bus, k.id, name)))
            }
            "/layout" -> layout(query, ::key)
            "/stats" -> JSONObject()
                .put("comma", model.live.comma?.let { c -> JSONObject().put("device", c.device).put("buses", c.buses).put("processes", c.processes).put("log", JSONArray(c.log().takeLast(LOG_LINES))) } ?: JSONObject.NULL)
                .put("dashkit", (model.live.commaDashKit ?: model.tx.status)?.let { d ->
                    JSONObject().put("build", d.build).put("metrics", d.metrics?.let { JSONArray(it.toList()) } ?: JSONObject.NULL).put("log", JSONArray(d.log().takeLast(LOG_LINES)))
                } ?: JSONObject.NULL)
            "/list" -> listLogs(query["q"].orEmpty())
            "/live" -> JSONObject(RemoteControl.answer("status", model.remoteState()))
            "/ble" -> JSONObject().put("linked", model.tx.linked).put("state", model.tx.bleState)
                .put("steps", JSONArray(model.tx.bleSteps.steps().map { JSONObject().put("t", it.millis).put("time", LinkLog.clock(it.millis)).put("step", it.text) }))
            "/open" -> openLogs(query["paths"] ?: query["path"] ?: throw IOException("path= or paths= under Download/CANLens wanted"))
            else -> throw IOException("unknown path $path: /status /messages /signals /values /changed /list /plot /stats /ble /live /name /rename /layout /open")
        }.toString()
    }

    /**
     * Signals with their layout. `key=` is that one signal; otherwise `q=` matches name, message name or id,
     * plotted signals included, so a layout written by [layout] can be read back.
     */
    private fun signals(query: Map<String, String>, format: (PlotKey) -> String): JSONArray {
        if ("key" in query) {
            val k = model.plotList(query["key"].orEmpty())?.first?.singleOrNull() ?: throw IOException("key=bus:id:signal wanted")
            val found = model.signalOf(k) ?: throw IOException("${format(k)}: no such signal")
            val message = if (found.third) found.first.name else "Decode's suggestion"
            return JSONArray().put(layoutJson(format(k), found.second, message))
        }
        return JSONArray(model.signalsMatching(query["q"].orEmpty(), LIMIT, includePlotted = true).map { (k, message) ->
            val signal = model.signalOf(k)?.second
            if (signal == null) JSONObject().put("key", format(k)).put("message", message) else layoutJson(format(k), signal, message)
        })
    }

    /**
     * Updates one signal in the loaded DBC and writes it the way a rename does: [DbcState.saveSignal] replaces the
     * in-memory definition before this returns, then the private copy, the outside file and the history backup.
     */
    private fun layout(query: Map<String, String>, format: (PlotKey) -> String): JSONObject {
        val k = model.plotList(query["key"].orEmpty())?.first?.singleOrNull() ?: throw IOException("key=bus:id:signal wanted")
        val label = format(k)
        val frame = model.messageOf(k) ?: throw IOException("$label: message not in the open data")
        val (decoder, signal) = model.dbc.loadedSignal(k.bus, k.id, k.signal) ?: throw IOException("$label: not a signal in a loaded DBC")
        val updated = try {
            SignalLayout.apply(signal, query, maxOf(decoder.length, frame.data.size))
        } catch (e: IllegalArgumentException) {
            throw IOException("$label: ${e.message ?: "invalid layout"}")
        }
        // the same layout again would rewrite the message and drop the file's original text for it
        val same = updated.start == signal.start && updated.size == signal.size && updated.littleEndian == signal.littleEndian &&
            updated.signed == signal.signed && updated.factor == signal.factor && updated.offset == signal.offset
        if (!same) runBlocking(Dispatchers.Main) { model.dbc.saveSignal(frame, updated, signal.name) }
        return layoutJson(label, updated)
    }

    /** [signal]'s layout as `/layout` and `/signals` report it. [message] is the DBC message name, when this is a list row. */
    private fun layoutJson(key: String, signal: Signal, message: String? = null): JSONObject {
        val out = JSONObject().put("key", key)
        if (message != null) out.put("message", message)
        for ((name, value) in SignalLayout.describe(signal)) when (value) {
            is Boolean -> out.put(name, value)
            is Int -> out.put(name, value)
            is Double -> out.put(name, value)
            else -> out.put(name, value.toString())
        }
        return out
    }

    /** Log files under Download/CANLens: MediaStore rows the app can see, and the folder tree when All files access is on. */
    private fun listLogs(q: String): JSONArray {
        val needle = q.lowercase()
        val byPath = linkedMapOf<String, JSONObject>()
        fun put(relative: String, size: Long?, modifiedSec: Long?) {
            if (!ApiLogPath.isListedRelative(relative)) return
            if (needle.isNotEmpty() && needle !in relative.lowercase()) return
            byPath.putIfAbsent(relative, JSONObject().put("path", relative)
                .put("size", size ?: JSONObject.NULL)
                .put("modified", modifiedSec ?: JSONObject.NULL))
        }
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.RELATIVE_PATH,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
            ),
            "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
            arrayOf("${ApiLogPath.ROOT}/%"),
            null,
        )?.use { rows ->
            val nameAt = rows.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
            val pathAt = rows.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH)
            val sizeAt = rows.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
            val modAt = rows.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
            while (rows.moveToNext()) {
                val folder = rows.getString(pathAt)?.replace("\\", "/") ?: continue
                if (!folder.startsWith("${ApiLogPath.ROOT}/")) continue
                val name = rows.getString(nameAt) ?: continue
                val relative = (folder.removePrefix("${ApiLogPath.ROOT}/").trimEnd('/') + "/" + name).trimStart('/')
                put(relative, rows.getLong(sizeAt).takeIf { !rows.isNull(sizeAt) }, rows.getLong(modAt).takeIf { !rows.isNull(modAt) })
            }
        }
        if (hasAllFilesAccess()) {
            val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CANLens")
            if (root.isDirectory) {
                root.walkTopDown().maxDepth(8).forEach { file ->
                    if (!file.isFile) return@forEach
                    val relative = file.relativeTo(root).path.replace("\\", "/")
                    put(relative, file.length(), file.lastModified() / 1000)
                }
            }
        }
        return JSONArray(byPath.values.sortedBy { it.getString("path") }.take(LIST_LIMIT))
    }

    /**
     * Opens [raw] (one relative path, or comma-separated paths) under Download/CANLens. A path that names a folder
     * opens every log file under it. Waits until [AppModel.openLogs] finishes.
     */
    private fun openLogs(raw: String): JSONObject {
        val parts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) throw IOException("path= or paths= under Download/CANLens wanted")
        val relativeFiles = parts.flatMap { expandPath(it) }.distinct()
        if (relativeFiles.isEmpty()) throw IOException("no log files matched under Download/CANLens")
        val uris = relativeFiles.map { resolveUri(it) }
        val done = CompletableDeferred<Unit>()
        runBlocking {
            withContext(Dispatchers.Main) {
                if (model.busy) throw IOException("busy: a load is already in progress")
                model.openLogs(uris) { loaded -> if (loaded) done.complete(Unit) else done.completeExceptionally(IOException("a live stream started; the log was not opened")) }
            }
            withTimeout(OPEN_TIMEOUT_MS) { done.await() }
        }
        return JSONObject()
            .put("paths", JSONArray(relativeFiles))
            .put("frames", model.store.frameCount)
            .put("messages", model.store.messages.size)
            .put("start", seconds(model.store.firstTime))
            .put("end", seconds(model.store.lastTime))
            .put("status", model.status)
    }

    /** One file, or every listed log under a folder path. */
    private fun expandPath(raw: String): List<String> {
        val relative = ApiLogPath.normalize(raw)
        if (relative.isEmpty()) throw IOException("path= must name a file or folder under Download/CANLens")
        // a concrete file
        if (ApiLogPath.isLogName(relative.substringAfterLast('/')) && canResolve(relative)) return listOf(relative)
        // a folder (or recording directory): every log under it
        val prefix = relative.trimEnd('/') + "/"
        val under = listedRelativePaths().filter { it.startsWith(prefix) }
        if (under.isNotEmpty()) return under
        if (canResolve(relative)) return listOf(relative)
        val hint = if (hasAllFilesAccess()) "not found"
        else "not found (grant All files access in Android Settings › Apps › CANLens to open Termux-copied files; CANLens recordings are visible either way)"
        throw IOException("$relative: $hint")
    }

    private fun listedRelativePaths(): List<String> {
        val out = linkedSetOf<String>()
        val rows = listLogs("")
        for (i in 0 until rows.length()) out += rows.getJSONObject(i).getString("path")
        return out.toList()
    }

    private fun canResolve(relative: String): Boolean = runCatching { resolveUri(relative); true }.getOrDefault(false)

    /** MediaStore URI when the app can see the file; else a file:// URI when All files access is on. */
    private fun resolveUri(relative: String): Uri {
        val normalized = ApiLogPath.normalize(relative)
        if (!ApiLogPath.isListedRelative(normalized)) throw IOException("$normalized: not a log file")
        findLog(normalized)?.let { return it }
        if (hasAllFilesAccess()) {
            val file = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CANLens/$normalized")
            if (file.isFile) return Uri.fromFile(file)
        }
        val hint = if (hasAllFilesAccess()) "not found"
        else "not readable (grant All files access, or open it once in the app)"
        throw IOException("$normalized: $hint")
    }


    /** All files access (API 30+); on Android 10 /list and /open use MediaStore only. */
    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /** The app's MediaStore row for [relative] under Download/CANLens, if any. */
    private fun findLog(relative: String): Uri? {
        val (folder, name) = runCatching { ApiLogPath.mediaStoreLocation(relative) }.getOrNull() ?: return null
        return context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ?",
            arrayOf(folder, name),
            null,
        )?.use { if (it.moveToFirst()) ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, it.getLong(0)) else null }
    }

    companion object {
        const val PORT = 62403
        /** Where the token files go, and their names: the read token's, and the full one's (only while changes are allowed). */
        private val FOLDER = Environment.DIRECTORY_DOWNLOADS + "/CANLens/"
        const val READ_FILE = "api-token.txt"
        const val WRITE_FILE = "api-token-write.txt"
        /** Preferences: whether the API runs, whether it may change things, and the two tokens. */
        const val ENABLED = "apiEnabled"
        private const val ALLOW_WRITES = "apiWrites"
        private const val FULL_TOKEN = "apiToken"
        private const val READ_TOKEN = "apiReadToken"
        private const val WORKERS = 4
        private const val TIMEOUT_MS = 5000
        private const val LIMIT = 500
        private const val LIST_LIMIT = 500
        private const val POINTS = 2000
        private const val LOG_LINES = 100
        /** Large rlogs can take minutes; Termux curl should use a matching --max-time. */
        private const val OPEN_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
