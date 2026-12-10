package com.ehoeve.canlens

import java.util.Locale
import java.util.Date
import java.text.SimpleDateFormat
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import com.ehoeve.canlens.core.Dbc
import com.ehoeve.canlens.core.DbcMessage
import com.ehoeve.canlens.core.FrameStore
import com.ehoeve.canlens.core.Signal
import com.ehoeve.canlens.core.Suggestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import androidx.core.content.edit

/**
 * A DBC in use and the bus it decodes ([ALL_BUSES] for every bus). Kept as a private copy in the app's files, and every
 * change is also written to the file it was opened from (or `Download/CANLens/dbc/` for one the app started), which
 * outlives the app.
 */
class LoadedDbc(val dbc: Dbc, val bus: Int)

const val ALL_BUSES = -1

/**
 * The bus a frame was seen on, as the DBC files know it: openpilot logs what the comma sent with 128 added (192 when the
 * bus refused it), and a merged recording's buses are numbered from [FrameStore.MERGED_BUS] up.
 */
fun sourceBus(bus: Int) = (bus and 63) % FrameStore.MERGED_BUS

/** The DBC files in use, and every change to them. [plots] follows when a plotted signal is renamed or deleted. */
class DbcState(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val scope: CoroutineScope,
    private val plots: MutableList<PlotKey>,
    private val report: (String) -> Unit,
) {
    private val folder = File(context.filesDir, "dbc").apply { mkdirs() }
    private val io = Dispatchers.IO.limitedParallelism(1)    // one write at a time, in order
    /** The DBCs whose state before this run's first change has been put in the history. */
    private val backedUp = HashSet<String>()

    val files = mutableStateListOf<LoadedDbc>()

    /**
     * Whether the open data numbers its buses as the DashKit does (0 chassis, 1 vehicle) rather than as the comma (0 party,
     * 1 vehicle, 2 Autopilot side, 3 the DashKit's chassis): each DBC keeps its bus for each, and switches with the data.
     */
    var dashKitLayout = false
        set(value) {
            if (field == value) return
            field = value
            for (i in files.indices) files[i] = LoadedDbc(files[i].dbc, busFor(files[i].dbc.name))
        }

    private fun busKey(name: String) = (if (dashKitLayout) "busDashKit:" else "bus:") + name

    /** A DBC's bus in this layout. Not set for the DashKit yet: the comma's, with its chassis (3) and party (0) buses swapped. */
    private fun busFor(name: String): Int = preferences.getInt(busKey(name), preferences.getInt("bus:$name", ALL_BUSES)
        .let { if (!dashKitLayout) it else when (it) { 3 -> 0; 0 -> 3; else -> it } })

    init {
        // parsed off the main thread (a big DBC takes a second); in place before anything opened meanwhile
        scope.launch {
            val loaded = withContext(Dispatchers.Default) {
                folder.listFiles().orEmpty().filterNot { it.name.endsWith(PART_FILE) }.sortedBy { it.name }
                    .mapNotNull { file -> runCatching { LoadedDbc(Dbc.parse(file.readText(), file.name), busFor(file.name)) }.getOrNull() }
            }
            files.addAll(0, loaded.filter { old -> files.none { it.dbc.name == old.dbc.name } })
        }
    }

    /**
     * The signal [name] of message [id] on [bus] in a DBC file the app has loaded, or null.
     * Phone sensors and openpilot's reference bus are built in: writing one would not change what [decoder] returns.
     */
    fun loadedSignal(bus: Int, id: Int, name: String): Pair<DbcMessage, Signal>? {
        val source = sourceBus(bus)
        if (source == PhoneSensors.PHONE_BUS || source == OpenpilotBus.BUS) return null
        val message = decoder(bus, id) ?: return null
        val signal = message.signals.firstOrNull { it.name == name } ?: return null
        return message to signal
    }

    /** The DBC message for a frame: a DBC assigned to that bus wins over one for all buses. */
    fun decoder(bus: Int, id: Int): DbcMessage? {
        val source = sourceBus(bus)
        if (source == PhoneSensors.PHONE_BUS) return PhoneSensors.DBC.messages[id]
        if (source == OpenpilotBus.BUS) return OpenpilotBus.DBC.messages[id]
        return owner(bus, id)?.dbc?.messages?.get(id)
    }

    /** The loaded DBC that defines message [id] for [bus]: the bus's own, else one for all buses, else the only one that defines it ([unique]). */
    private fun owner(bus: Int, id: Int): LoadedDbc? {
        val source = sourceBus(bus)
        return files.firstOrNull { it.bus == source && id in it.dbc.messages }
            ?: files.firstOrNull { it.bus == ALL_BUSES && id in it.dbc.messages }
            ?: if (id in unique()) files.firstOrNull { id in it.dbc.messages } else null
    }

    private var uniqueOf: Pair<List<LoadedDbc>, Map<Int, DbcMessage>> = emptyList<LoadedDbc>() to emptyMap()

    /**
     * Messages that only one of the DBCs defines, whatever its bus: a frame on a bus whose DBC lacks it (the party bus
     * carries chassis messages, say) is read with it. An id that two DBCs define differently is left alone.
     */
    private fun unique(): Map<Int, DbcMessage> {
        // the list as it is now, another object after every change (the state list's own hashCode never changes)
        val stamp = files.toList()
        if (uniqueOf.first !== stamp) uniqueOf = stamp to files.flatMap { it.dbc.messages.values }.groupBy { it.id }
            .filterValues { list -> list.distinctBy { it.name }.size == 1 }.mapValues { it.value.first() }
        return uniqueOf.second
    }

    fun open(uri: Uri) {
        scope.launch {
            try {
                val name = context.displayName(uri).replace('/', '_')
                val bytes = withContext(Dispatchers.IO) { (context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $name")).use { it.readBytes() } }
                val text = bytes.toString(Charsets.ISO_8859_1)
                val dbc = withContext(Dispatchers.Default) { Dbc.parse(text, name) }
                if (dbc.messages.isEmpty()) throw IOException("$name has no messages")
                withContext(io) { File(folder, name).writeWhole(text, Charsets.ISO_8859_1) }
                // changes go back to this file, also after a restart, as long as nothing else changed it; a document
                // that can only be read is kept readable, and changes go to a copy in Downloads
                val resolver = context.contentResolver
                val writable = runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }.isSuccess
                if (!writable) runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                (if (writable) preferences.edit().putString("uri:$name", uri.toString()).putString("seen:$name", fingerprint(bytes)) else preferences.edit().remove("uri:$name").remove("seen:$name")).apply()
                if (!writable) report("$name can only be read where it is: changes to it go to a copy in Download/CANLens/dbc/")
                // the app's earlier versions of a file by this name are not this one's
                forget(name)
                files.removeAll { it.dbc.name == name }
                files += LoadedDbc(dbc, busFor(name))
            } catch (e: Exception) {
                report("DBC: ${e.message}")
            }
        }
    }

    fun setBus(index: Int, bus: Int) {
        val old = files[index]
        files[index] = LoadedDbc(old.dbc, bus)
        preferences.edit { putInt(busKey(old.dbc.name), bus) }
    }

    fun remove(index: Int) {
        val old = files.removeAt(index)
        val name = old.dbc.name
        preferences.edit { remove("bus:$name"); remove("busDashKit:$name") }
        // after the writes still waiting on [io]: one of them would make the file, and its outside copy, again
        scope.launch(io) {
            File(folder, name).delete()
            preferences.edit { remove("uri:$name"); remove("seen:$name") }
        }
        // Undo doesn't bring a removed DBC back
        forget(old.dbc.name)
    }

    /** Takes [name] out of the history, and backs it up again before its next change. */
    private fun forget(name: String) {
        history.removeAll { change -> change.files.any { it.first == name } }
        canUndo = history.isNotEmpty()
        backedUp.remove(name)
    }

    fun export(index: Int, uri: Uri) {
        val text = files[index].dbc.write()
        scope.launch(Dispatchers.IO) {
            val result = runCatching { (context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("can't write")).use { it.write(text.toByteArray(Charsets.ISO_8859_1)) } }
            withContext(Dispatchers.Main) { report(result.fold({ "DBC saved" }, { "DBC not saved: ${it.message}" })) }
        }
    }

    /** A new, empty DBC for [message]'s bus, named after it and not after any DBC in [dbcs]. */
    private fun newDbc(dbcs: List<LoadedDbc>, message: FrameStore.Message): LoadedDbc {
        val bus = sourceBus(message.bus)
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) "canlens-bus$bus.dbc" else "canlens-bus$bus-$it.dbc" }.first { n -> dbcs.none { it.dbc.name == n } }
        return LoadedDbc(Dbc(name, emptyMap()), bus)
    }

    /** Adds or replaces a signal in the DBC that decodes [message], or in a new DBC for its bus if none does. */
    fun saveSignal(message: FrameStore.Message, signal: Signal, replaces: String?) {
        val index = indexFor(files, message)
        val old = if (index >= 0) files[index] else newDbc(files, message)
        val plotsBefore = plots.toList()
        var dbc = old.dbc
        // a renamed signal keeps its status
        val status = replaces?.let { dbc.statuses[message.id to it] }
        if (replaces != null && replaces != signal.name) dbc = dbc.withoutSignal(message.id, replaces).withStatus(message.id, signal.name, status)
        dbc = dbc.withSignal(message.id, "NEW_%X".format(message.id), message.data.size, signal)
        if (replaces != null && replaces != signal.name) {
            val at = plots.indexOf(PlotKey(message.bus, message.id, replaces))
            val renamed = PlotKey(message.bus, message.id, signal.name)
            // a plot keeps one key per signal: if the new name was plotted already, the old one's plot goes
            if (at >= 0) { if (renamed in plots) plots.removeAt(at) else plots[at] = renamed }
        }
        replace(listOf(index to LoadedDbc(dbc, old.bus)), plotsBefore.takeIf { it != plots })
    }

    /** Names [message] in the DBC that decodes it, or in a new DBC for its bus if none does. A DBC name is letters, digits and _. */
    fun renameMessage(message: FrameStore.Message, name: String) {
        val clean = name.trim().replace(Regex("\\W"), "_")
        if (clean.isEmpty()) return
        val index = indexFor(files, message)
        val old = if (index >= 0) files[index] else newDbc(files, message)
        replace(index, LoadedDbc(old.dbc.withMessageName(message.id, clean, message.data.size), old.bus))
    }

    fun deleteSignal(message: FrameStore.Message, name: String) {
        val index = indexFor(files, message)
        val plotsBefore = plots.toList()
        plots.remove(PlotKey(message.bus, message.id, name))
        if (index >= 0) replace(listOf(index to LoadedDbc(files[index].dbc.withoutSignal(message.id, name), files[index].bus)), plotsBefore.takeIf { it != plots })
    }

    /** How sure the decoding of a signal is: guess, plotted or confirmed; null when not said. */
    fun status(bus: Int, id: Int, name: String): String? = owner(bus, id)?.dbc?.statuses?.get(id to name)

    fun setStatus(message: FrameStore.Message, name: String, status: String?) {
        val index = indexFor(files, message)
        if (index >= 0) replace(index, LoadedDbc(files[index].dbc.withStatus(message.id, name, status), files[index].bus))
    }

    /** Adds every suggested signal to the DBC its message belongs in; each DBC file is written once. */
    fun add(suggestions: List<Suggestion>) {
        val working = files.toMutableList()
        val changed = LinkedHashSet<Int>()
        for (suggestion in suggestions) {
            val message = suggestion.message
            var index = indexFor(working, message)
            if (index < 0) { working += newDbc(working, message); index = working.lastIndex }
            // a field every repeat of a marker test agreed on is confirmed; anything else Decode found is a guess
            working[index] = LoadedDbc(working[index].dbc.withSignal(message.id, suggestion.messageName ?: "NEW_%X".format(message.id), message.data.size, suggestion.signal)
                .withStatus(message.id, suggestion.signal.name, if (suggestion.confidence >= 0.95 && suggestion.signal.name.startsWith("EVT_")) "confirmed" else "guess"), working[index].bus)
            changed += index
        }
        val existing = files.size
        replace(changed.map { (if (it < existing) it else -1) to working[it] })   // one Undo for all of them
    }

    /** The file a signal of [message] would be saved in: one for all buses covers the same id on each of them. */
    fun target(message: FrameStore.Message): String = indexFor(files, message).let { if (it >= 0) files[it].dbc.name else newDbc(files, message).dbc.name }

    /** The DBC in [dbcs] a signal of [message] belongs in, or -1: one that has the message, else one for its bus, else one for all buses. */
    private fun indexFor(dbcs: List<LoadedDbc>, message: FrameStore.Message): Int {
        val bus = sourceBus(message.bus)
        val exact = dbcs.indexOfFirst { it.bus == bus && message.id in it.dbc.messages }
        if (exact >= 0) return exact
        val shared = dbcs.indexOfFirst { it.bus == ALL_BUSES && message.id in it.dbc.messages }
        if (shared >= 0) return shared
        // read with another bus's DBC, the only one that defines it (unique()): changed there, not begun again in its own bus's
        val defining = dbcs.filter { message.id in it.dbc.messages }
        if (defining.distinctBy { it.dbc.messages[message.id]?.name }.size == 1) return dbcs.indexOf(defining[0])
        return dbcs.indexOfFirst { it.bus == bus }.takeIf { it >= 0 } ?: dbcs.indexOfFirst { it.bus == ALL_BUSES }
    }

    /**
     * One change the app made, for Undo: each DBC it touched as it was before (null: it didn't exist), and the plots
     * before it when it changed them.
     */
    private class Change(val files: List<Pair<String, LoadedDbc?>>, val plots: List<PlotKey>?)

    /** The changes, newest last. */
    private val history = ArrayDeque<Change>()
    var canUndo by mutableStateOf(false); private set

    /** Puts back the DBCs, and the plots, as they were before the last change the app made. */
    fun undo() {
        val change = history.removeLastOrNull() ?: return
        canUndo = history.isNotEmpty()
        for ((name, before) in change.files) {
            val index = files.indexOfFirst { it.dbc.name == name }
            // a DBC's bus isn't part of a change (Set bus isn't undone), and the one kept may be another layout's
            // (comma or DashKit numbering): it stays on the bus it has now
            if (before == null) { if (index >= 0) remove(index) } else write(index, if (index >= 0) LoadedDbc(before.dbc, files[index].bus) else before)
        }
        change.plots?.let { plots.clear(); plots.addAll(it) }
        report("Undone")
    }

    private fun replace(index: Int, value: LoadedDbc) = replace(listOf(index to value))

    /** Writes each (index in [files] or -1 for a new one, DBC) as one change, Undo-able at once. */
    private fun replace(changes: List<Pair<Int, LoadedDbc>>, plotsBefore: List<PlotKey>? = null) {
        if (changes.isEmpty()) return
        history.addLast(Change(changes.map { (_, value) -> value.dbc.name to files.firstOrNull { it.dbc.name == value.dbc.name } }, plotsBefore))
        if (history.size > 30) history.removeFirst()
        canUndo = true
        for ((index, value) in changes) write(index, value)
    }

    private fun write(index: Int, value: LoadedDbc) {
        if (index >= 0) files[index] = value else files += value
        preferences.edit { putInt(busKey(value.dbc.name), value.bus) }
        val name = value.dbc.name
        val first = backedUp.add(name)
        scope.launch(io) {
            // built here, not on the main thread: a big DBC takes a while; [io] runs one write at a time, in order
            val text = value.dbc.write()
            if (first) runCatching { backUp(name) }
            runCatching { File(folder, name).writeWhole(text, Charsets.ISO_8859_1) }
            val bytes = text.toByteArray(Charsets.ISO_8859_1)
            try {
                var uri = outside(name)
                // changed by something else since the app read or wrote it: that stays, the app's version goes to a new copy
                val changed = changedOutside(name, uri)
                if (changed) { preferences.edit { remove("uri:$name"); remove("seen:$name") }; uri = outside(name) }
                (context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("can't write the file")).use { it.write(bytes) }
                preferences.edit { putString("seen:$name", fingerprint(bytes)) }
                if (changed) withContext(Dispatchers.Main) { report("$name was changed outside the app, so it was left as it is: the app's version is in a new copy in Download/CANLens/dbc/") }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // gone, or no longer allowed: the next change goes to a new copy; anything else may pass, the file is kept
                val lost = e is SecurityException || e is FileNotFoundException
                if (lost) preferences.edit { remove("uri:$name"); remove("seen:$name") }
                withContext(Dispatchers.Main) { report("$name: only saved inside the app this time (${e.message ?: "can't write the file"})") }
            }
        }
    }

    /** Whether the file at [uri] differs from what the app last read from it or wrote to it; false when that isn't known. */
    private fun changedOutside(name: String, uri: Uri): Boolean {
        val seen = preferences.getString("seen:$name", null) ?: return false
        val now = (context.contentResolver.openInputStream(uri) ?: throw IOException("can't read the file")).use { it.readBytes() }
        return fingerprint(now) != seen
    }

    private fun fingerprint(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Copies [name] as it is before this run's first change to `Download/CANLens/dbc/history/`, under its name and
     * the time, and keeps the newest [HISTORY] of them: a wrong turn can be taken back days later.
     */
    private fun backUp(name: String) {
        val before = File(folder, name).takeIf { it.exists() }?.readBytes() ?: return
        val resolver = context.contentResolver
        val path = Environment.DIRECTORY_DOWNLOADS + "/CANLens/dbc/history/"
        val stem = name.removeSuffix(".dbc")
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$stem.${SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date())}.dbc")
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, path)
        }) ?: return
        resolver.openOutputStream(uri)?.use { it.write(before) }
        // the names sort by time: all but the newest go
        val old = ArrayList<Pair<String, Long>>()
        val mine = Regex(Regex.escape(stem) + """\.\d{4}-\d\d-\d\d-\d{6}\.dbc""")   // LIKE alone would take another DBC's copies along
        resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
            "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?", arrayOf(path, "$stem.%.dbc"), null)?.use { rows ->
            while (rows.moveToNext()) if (mine.matches(rows.getString(1))) old += rows.getString(1) to rows.getLong(0)
        }
        for ((_, id) in old.sortedByDescending { it.first }.drop(HISTORY)) resolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null)
    }

    /** The file outside the app that [name] is kept in: the one it was opened from, else a new one in `Download/CANLens/dbc/`. */
    private fun outside(name: String): Uri = preferences.getString("uri:$name", null)?.let(Uri::parse) ?: (context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CANLens/dbc")
    }) ?: throw IOException("can't create it in Downloads")).also { preferences.edit { putString("uri:$name", it.toString()) } }

    private companion object { const val HISTORY = 10 }
}
