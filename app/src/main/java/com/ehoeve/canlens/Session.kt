package com.ehoeve.canlens

import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.edit

/**
 * Named workspaces. A session is which logs are open and what was set up to look at them: plots, marks, markers,
 * cursor and the frames filter. It is written when the app is left or another session is opened, and the one in use
 * comes back when the app starts. DBC files are shared by all sessions.
 */
class SessionState(private val model: AppModel, private val context: Context, private val preferences: SharedPreferences) {
    private val folder = File(context.filesDir, "sessions").apply { mkdirs() }

    var current by mutableStateOf(preferences.getString("session", null) ?: DEFAULT); private set
    val names = mutableStateListOf<String>().apply {
        addAll((folder.list().orEmpty().filter { it.endsWith(".json") }.map { it.removeSuffix(".json") } + current).distinct().sorted())
    }

    private fun file(name: String) = File(folder, "$name.json")

    /** Writes the sessions' files, one thing after the other, off the main thread (a save is flushed to the disk). */
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "session-writer") }

    /** The model is gone: the writes still queued finish, then the writer's thread ends instead of idling for good. */
    fun close() = writer.shutdown()

    /** Waits for the writes still queued, before a session's file is read. */
    private fun settled() { runCatching { writer.submit {}.get() } }

    /**
     * False while the app holds nothing of the session in use: it started without reopening it (the setting is off, or
     * its logs crashed the app last time). Leaving the app then must not write the empty workspace over the saved one;
     * once a log is opened or recorded, that is the session again.
     */
    private var holding = true

    /**
     * Where the open part of a log too big to load at once starts (source clock, the `from` of [AppModel.openLogs]);
     * null when the logs were loaded from their start. Set by [AppModel] whenever logs are opened, closed or a stream starts.
     */
    var part: Long? = null
    /** With [part]: how many frames at that very time the part before it holds (the `skip` of [AppModel.openLogs]). */
    var partSkip = 0

    fun save() {
        if (model.busy) return   // half-loaded data is not the session
        if (!holding && model.logs.isEmpty() && model.live.recorded == null) return
        holding = true
        val trace = model.trace
        val plot = model.plot
        val json = JSONObject()
            .put("logs", JSONArray(model.logs.ifEmpty { listOfNotNull(model.live.recorded) }.map { it.toString() }))
            .put("merged", JSONArray(model.mergedLogs.flatten().map { it.toString() }))
            .put("mergedSizes", JSONArray(model.mergedLogs.map { it.size }))
            // the markers' times are in the part's own: the same part comes back
            .put("from", part?.takeIf { model.logs.isNotEmpty() } ?: JSONObject.NULL)
            .put("skip", partSkip)
            // a plotted Decode suggestion isn't in any DBC: it can't come back
            .put("plots", JSONArray(plot.keys.filter { it !in plot.unsaved }.map { JSONObject().put("bus", it.bus).put("id", it.id).put("signal", it.signal) }))
            .put("markers", JSONArray(trace.markers.map { JSONObject().put("time", it.time).put("note", it.note) }))
            .put("cursor", trace.cursorNow).put("markA", trace.markA ?: JSONObject.NULL).put("markB", trace.markB ?: JSONObject.NULL)
            .put("filter", trace.filter).put("fixed", trace.fixed)
            .put("overlay", plot.overlay).put("sharedScale", plot.sharedScale)
            .put("viewStart", plot.view.start.toDouble()).put("viewEnd", plot.view.end.toDouble())
        // built here, from the state on the main thread; written on [writer]
        val text = json.toString()
        val target = file(current)
        val sessions = names.toList()
        // refused once [close]d: the model is gone
        runCatching {
            writer.execute {
                runCatching { target.writeWhole(text) }
                runCatching { releaseUnused(sessions) }
            }
        }
    }

    /** Gives back the lasting access to documents no session opens and no DBC is saved to (Android allows only so many). */
    private fun releaseUnused(sessions: List<String>) {
        val keep = HashSet<String>()
        for (name in sessions) {
            val json = runCatching { JSONObject(file(name).readText()) }.getOrNull() ?: continue
            for (key in listOf("logs", "merged")) json.optJSONArray(key)?.let { list -> for (i in 0 until list.length()) keep += list.getString(i) }
        }
        for ((key, value) in preferences.all) if (key.startsWith("uri:") && value is String) keep += value
        val resolver = context.contentResolver
        for (grant in resolver.persistedUriPermissions) {
            if (grant.uri.toString() in keep) continue
            val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            runCatching { resolver.releasePersistableUriPermission(grant.uri, flags) }
        }
    }

    /** Saves the session in use and opens [name]. */
    fun open(name: String) {
        if (name == current || model.busy) return
        save()
        use(name)
        load(false)
    }

    /** Saves the session in use and starts an empty one. Names keep letters, digits, spaces, dots and dashes. */
    fun create(name: String) {
        val clean = name.trim().replace(Regex("[^\\w .-]"), "_").take(40)
        if (clean.isEmpty() || clean in names || model.busy) return
        save()
        use(clean)
        names += clean
        names.sort()
        model.closeLogs()
        val trace = model.trace
        val plot = model.plot
        trace.filter = ""; trace.fixed = false; plot.overlay = false; plot.sharedScale = false
        save()
    }

    fun delete(name: String) {
        if (model.busy) return
        // after a save of it still queued, which would make it again
        val gone = file(name)
        runCatching { writer.execute { gone.delete() } }
        names.remove(name)
        if (name != current) return
        use(names.firstOrNull() ?: DEFAULT)
        if (current !in names) names += current
        load(false)
    }

    /** Whether the app reopens the session's logs when it starts; off, it starts empty and the saved session is left as it is until a log is opened. */
    var reopenAtStart by mutableStateOf(preferences.getBoolean("reopenAtStart", true))
        private set

    fun setReopen(on: Boolean) { reopenAtStart = on; preferences.edit { putBoolean("reopenAtStart", on) } }

    /** At the start of the app: the session it was left in. */
    fun restore() {
        if (!reopenAtStart) { holding = false; return }
        // the file is read off the main thread, so the first screen doesn't wait on storage; saving waits until it is applied ([holding])
        model.viewModelScope.launch { load(true, withContext(Dispatchers.IO) { read() }) }
    }

    /** The current session's file, once pending writes are done; null when there is none or it doesn't read. */
    private fun read(): JSONObject? {
        settled()
        return runCatching { JSONObject(file(current).readText()) }.getOrNull()
    }

    private fun use(name: String) {
        holding = true
        current = name
        preferences.edit { putString("session", name) }
    }

    /** The session is not put back: no restore left marked as running, and not saved over until something is open. */
    private fun giveUp() {
        preferences.edit { putBoolean(RESTORING, false) }
        holding = false
    }

    private fun load(starting: Boolean, json: JSONObject? = read()) {
        if (json == null) { if (!starting) model.closeLogs(); return }
        // a stream started before the file was read (a remote start, a quick tap on Live) keeps the screen: loading would stop it
        if (starting && model.live.source != LiveSource.NONE) { holding = false; return }
        fun uris(key: String) = json.optJSONArray(key)?.let { list -> List(list.length()) { Uri.parse(list.getString(it)) } }.orEmpty()
        val logs = uris("logs")
        // a log that crashed the app while it was reopened at the start is not tried again
        if (starting && preferences.getBoolean(RESTORING, false)) { giveUp(); return }
        val settle = { apply(json); preferences.edit { putBoolean(RESTORING, false) } }
        if (logs.isEmpty()) { if (!starting) model.closeLogs(); settle(); return }
        // written before the logs are opened, not later: if opening one crashes the app, the next start must see it
        if (starting) preferences.edit(commit = true) { putBoolean(RESTORING, true) }
        val merged = uris("merged")
        val from = if (json.isNull("from")) null else json.optLong("from")
        // each merge again on its own, for its own buses and clock shift; a session from before has them as one
        val sizes = json.optJSONArray("mergedSizes")?.let { list -> List(list.length()) { list.getInt(it) } } ?: listOfNotNull(merged.size.takeIf { it > 0 })
        var at = 0
        val merges = sizes.map { size -> merged.subList(at, at + size).also { at += size } }
        // with no frames to merge onto (the main log didn't load), the merges stay in the session for the next time
        fun merge(index: Int) {
            // a stream that took the store (a merge before this one failed for it) keeps the screen
            if (model.live.source != LiveSource.NONE) { giveUp(); return }
            if (index < merges.size && model.store.frameCount == 0L) model.keepMerges(merges.subList(index, merges.size))
            if (index == merges.size || model.store.frameCount == 0L) settle() else model.mergeLogs(merges[index], true) { merge(index + 1) }
        }
        // a stream that started while the logs loaded keeps the screen, as above
        model.openLogs(logs, from, json.optInt("skip")) { loaded -> if (loaded) merge(0) else giveUp() }
    }

    /** Puts back what was set up; runs after the session's logs are loaded, when every part has been reset for them. */
    private fun apply(json: JSONObject) {
        val trace = model.trace
        val plot = model.plot
        plot.keys.clear()
        json.optJSONArray("plots")?.let { list -> for (i in 0 until list.length()) list.getJSONObject(i).let { plot.keys += PlotKey(it.getInt("bus"), it.getInt("id"), it.getString("signal")) } }
        json.optJSONArray("markers")?.let { list ->
            trace.markers.clear()
            for (i in 0 until list.length()) list.getJSONObject(i).let { trace.markers += Marker(it.getInt("time"), it.getString("note")) }
        }
        trace.cursor = json.optInt("cursor", trace.cursor)
        trace.markA = if (json.isNull("markA")) null else json.optInt("markA")
        trace.markB = if (json.isNull("markB")) null else json.optInt("markB")
        trace.filter = json.optString("filter")
        trace.fixed = json.optBoolean("fixed")
        plot.overlay = json.optBoolean("overlay")
        plot.sharedScale = json.optBoolean("sharedScale")
        if (json.has("viewStart") && model.store.frameCount > 0) plot.view.show(json.optDouble("viewStart").toFloat(), json.optDouble("viewEnd").toFloat())
    }

    private companion object {
        const val DEFAULT = "Default"
        const val RESTORING = "restoring"
    }
}

/** Lists the sessions: tap one to open it, or name a new one. */
@Composable
fun SessionSheet(model: AppModel, onClose: () -> Unit) {
    val session = model.session
    var name by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Sessions", style = MaterialTheme.typography.titleLarge)
            Hint("A session keeps its logs, plots, marks, markers and filter. The one in use is saved when you leave the app and comes back when you open it.")
            Row(Modifier.fillMaxWidth().toggleable(session.reopenAtStart, role = Role.Switch) { session.setReopen(it) }, verticalAlignment = Alignment.CenterVertically) {
                Text("Reopen its logs when the app starts", Modifier.weight(1f))
                Switch(session.reopenAtStart, null)
            }
            for (other in session.names.toList()) {
                val active = other == session.current
                Surface(onClick = { session.open(other); onClose() }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(other, Modifier.weight(1f), fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
                        if (active) Icon(Icons.Default.Check, "In use", tint = MaterialTheme.colorScheme.primary)
                        IconButton(onClick = { session.delete(other) }) { Icon(Icons.Default.Delete, "Delete $other") }
                    }
                }
            }
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("New session") })
            Button(enabled = name.isNotBlank(), onClick = { session.create(name); onClose() }, modifier = Modifier.fillMaxWidth()) { Text("Start an empty session") }
        }
    }
}
