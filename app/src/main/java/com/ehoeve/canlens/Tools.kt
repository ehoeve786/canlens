package com.ehoeve.canlens

import com.ehoeve.canlens.core.NamingProvider

import com.ehoeve.canlens.core.AutoDecode
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.rememberCoroutineScope
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ehoeve.canlens.core.FieldMatch
import com.ehoeve.canlens.core.FrameStore
import com.ehoeve.canlens.core.Suggestion

/** Finds where a signal lives: by what its value was at known moments, or by a known signal it moves with. */
@Composable
fun FindScreen(model: AppModel, onBack: () -> Unit, onPick: (FieldMatch) -> Unit) {
    var tolerance by remember { mutableStateOf("1") }
    val results = model.signals.findResults
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Decimal)
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = { Text("Find a signal", style = MaterialTheme.typography.titleMedium) },
            )
        },
        bottomBar = { TimeBar(model, Modifier.navigationBarsPadding()) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                SectionTitle("By its value")
                Hint("Move the cursor to a moment when you know what the value was, add a point and type the value. Points with different values narrow it down; three or more also find an offset.")
            }
            items(model.signals.findPoints.size) { index ->
                val point = model.signals.findPoints[index]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("%.2f s".format(seconds(point.time)), Modifier.width(96.dp), fontFamily = MONO)
                    OutlinedTextField(point.value, { point.value = it }, Modifier.weight(1f), singleLine = true, label = { Text("Value then") }, keyboardOptions = numbers)
                    IconButton(onClick = { model.signals.findPoints.removeAt(index) }) { Icon(Icons.Default.Delete, "Remove point") }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { model.signals.findPoints += FindPoint(model.trace.cursorNow) }) { Icon(Icons.Default.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Point at cursor") }
                    OutlinedTextField(tolerance, { tolerance = it }, Modifier.width(88.dp), singleLine = true, label = { Text("±") }, keyboardOptions = numbers)
                    Button(enabled = !model.signals.searching && model.signals.findPoints.isNotEmpty(), onClick = { model.signals.searchByValue(tolerance.toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0) }) {
                        Icon(Icons.Default.Search, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Search")
                    }
                }
                HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 6.dp))
                SectionTitle("By a signal it moves with")
                if (model.plot.keys.isEmpty()) Hint("Plot a known signal first: open its message and tick it. It then appears here.")
                else Hint("Lists the fields in other messages that rise and fall with a plotted signal, scaled to its units.")
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (key in model.plot.keys.toList()) {
                            AssistChip(enabled = !model.signals.searching, onClick = { model.signals.searchCorrelated(key) }, label = { Text("${hexId(key.id)} · ${key.signal}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) })
                        }
                    }
                }
                if (model.signals.findStatus.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    Hint(model.signals.findStatus)
                }
                if (model.signals.searching) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
            }
            items(results.size) { index ->
                val match = results[index]
                val signal = match.signal
                Surface(onClick = { onPick(match) }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(Modifier.fillMaxWidth().padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        BusBadge(match.message.bus)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(hexId(match.message.id), fontFamily = MONO, fontWeight = FontWeight.Bold)
                                Text(model.dbc.decoder(match.message.bus, match.message.id)?.name ?: "", Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                            Hint("start ${signal.start} · ${signal.size} bits · ${if (signal.littleEndian) "little" else "big"}-endian${if (signal.signed) " · signed" else ""} · ×${"%.4g".format(signal.factor)}" +
                                if (signal.offset != 0.0) " ${"%+.4g".format(signal.offset)}" else "")
                        }
                        Pill(if (model.signals.findByCorrelation) "r %.3f".format(match.score) else "±%.2g".format(match.score))
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
                    }
                }
            }
        }
    }
}

/** Asks for the note of a marker whose moment was already taken. Tapping outside keeps the marker with its default note. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkerDialog(model: AppModel, pending: PendingMarker, onClose: () -> Unit) {
    val default = "Marker ${model.trace.markers.size + 1}"
    var note by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    fun save() { model.addMarker(pending, note.trim().ifEmpty { default }); onClose() }
    AlertDialog(
        onDismissRequest = { save() },
        confirmButton = { Button(onClick = { save() }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Discard") } },
        title = { Text("Marker at %.2f s".format(seconds(pending.time))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, label = { Text("What happened, or name=number") }, placeholder = { Text(default) })
                // one tap saves the marker with a note used before; a reading's name ("range=") waits for its number
                if (model.recentNotes.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    model.recentNotes.forEach { recent ->
                        AssistChip(onClick = { if (recent.endsWith("=")) { note = recent; focus.requestFocus() } else { model.addMarker(pending, recent); onClose() } }, label = { Text(recent, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                    }
                }
                Hint("A number you read off the car's screen goes in as name=number, like range=312. From five readings of one name on, Decode looks for the field that carries it.")
                if (pending.fileMicros != null) Hint("Written into the recording too.")
            }
        },
    )
}

@Composable
fun MarkerSheet(model: AppModel, onClose: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Markers", style = MaterialTheme.typography.titleLarge)
            Hint("Tap one to move the cursor there. A–B puts the marks from 1 s before to 2 s after it.")
            val (readings, done) = model.trace.markers.toList().partition { AutoDecode.READING.matches(it.note) }
            readings.groupBy { AutoDecode.READING.find(it.note)!!.groupValues[1].lowercase() }.forEach { (name, of) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Hint("${of.size} readings of $name", Modifier.weight(1f))
                    TextButton(onClick = { model.trace.markers.removeAll(of) }) { Text("Remove") }
                }
            }
            done.forEach { marker ->
                Surface(onClick = { model.trace.cursor = marker.time; model.trace.followLive = false; onClose() }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.width(88.dp)) {
                            Text("%.2f s".format(seconds(marker.time)), fontFamily = MONO)
                            model.store.clock(marker.time)?.let { Text(it, fontFamily = MONO, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        Text(marker.note, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = {
                            model.trace.markA = (marker.time - FrameStore.TICKS_PER_SECOND.toInt()).coerceAtLeast(model.store.firstTime)
                            model.trace.markB = (marker.time + 2 * FrameStore.TICKS_PER_SECOND.toInt()).coerceAtMost(model.store.lastTime)
                        }) { Text("A–B") }
                        IconButton(onClick = { model.trace.markers.remove(marker) }) { Icon(Icons.Default.Delete, "Remove marker") }
                    }
                }
            }
        }
    }
}

/** Asks for an API key for the first empty chain entry (or adds Gemini), then [onAsk]; [sent] says what is sent. */
@Composable
fun NamingKeyDialog(model: AppModel, title: String, sent: String, onClose: () -> Unit, onAsk: () -> Unit) {
    var key by remember { mutableStateOf("") }
    val target = model.namingChain.firstOrNull { model.entryKey(it.id).isEmpty() }
    val label = target?.provider?.label ?: NamingProvider.GEMINI.label
    val where = when (target?.provider ?: NamingProvider.GEMINI) {
        NamingProvider.GROK -> "an xAI API key (console.x.ai). It stays on this phone and goes only to api.x.ai."
        NamingProvider.GEMINI -> "a Gemini API key (aistudio.google.com / AI Studio). It stays on this phone and goes only to Google."
        NamingProvider.OPENROUTER -> "an OpenRouter API key (openrouter.ai/keys). It stays on this phone and goes only to OpenRouter."
        NamingProvider.MISTRAL -> "a Mistral API key (console.mistral.ai). It stays on this phone and goes only to Mistral."
        NamingProvider.CUSTOM -> "an API key for your custom OpenAI-compatible endpoint. It stays on this phone."
        NamingProvider.CLAUDE -> "an Anthropic API key (console.anthropic.com). It stays on this phone and goes only to Anthropic."
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Hint("$sent Add $where Prefer cheap entries (Gemini / OpenRouter free / Mistral Small) in Settings › Naming.")
                OutlinedTextField(key, { key = it }, singleLine = true, label = { Text("$label API key") }, visualTransformation = PasswordVisualTransformation())
            }
        },
        confirmButton = {
            TextButton(enabled = key.isNotBlank(), onClick = {
                if (target != null) model.setEntryKey(target.id, key)
                else model.addNamingEntry(NamingProvider.GEMINI, key = key)
                onClose(); onAsk()
            }) { Text("Ask") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

/** Runs the automatic decoder and lists what it proposes, to be reviewed and added to the DBC. */
@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun AutoDecodeScreen(model: AppModel, onBack: () -> Unit, onPlots: () -> Unit, onPick: (Suggestion) -> Unit) {
    var showPlain by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // saved into a DBC since (from the editor, say) is no longer a suggestion: its bits are taken.
    // a CANLens correction may share bits with a stale community signal; it stays until that same layout is saved
    val dbcs = model.dbc.files.toList()
    val all = remember(model.signals.autoResults, dbcs) {
        model.signals.autoResults.filter { s ->
            val known = model.dbc.decoder(s.message.bus, s.message.id)?.signals.orEmpty().filter { it.muxValue < 0 || s.signal.muxValue < 0 || it.muxValue == s.signal.muxValue }
            val signal = s.signal
            val already = known.any { it.start == signal.start && it.size == signal.size && it.littleEndian == signal.littleEndian && it.signed == signal.signed && it.factor == signal.factor && it.offset == signal.offset && it.muxValue == signal.muxValue }
            !already && (signal.isMultiplexor || s.overlaps || known.none { k -> k.bits.any { it in signal.bits } })
        }
    }
    // events: fields that changed together at one moment, by their number, to look at and name as one
    val events = model.signals.events(all)
    // what each event most likely was: the rarest named signal that changed with it (bus 8's gear, doors, belt…)
    // worked out once per decode, by the model
    val hints = model.eventHints
    var naming by remember { mutableStateOf<Int?>(null) }
    var keying by remember { mutableStateOf(false) }
    if (keying) NamingKeyDialog(model, "Name the events", "The model is sent what changed at each event (its fields and the named signals around it), not the log.",
        onClose = { keying = false }) { model.nameEvents(events) }
    naming?.let { number ->
        val at = events[number]?.first()?.at
        val claude = at?.let { model.claudeNames[it] }
        var name by remember(number) { mutableStateOf(claude?.first?.takeIf { it != "unclear" }.orEmpty()) }
        if (at == null) naming = null else AlertDialog(
            onDismissRequest = { naming = null },
            title = { Text("Event $number at %.1f s".format(seconds(at))) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Hint("${events[number]!!.size} fields changed here and hardly ever else. Plot them to see what happened; name it and they are all listed under that name, ticked.")
                    hints[number]?.let { Hint("$it changed within half a second of them, and rarely otherwise: likely what this was. Check it on the plot.") }
                    claude?.let { (what, why) -> Hint("${model.namingLabel}: $what. $why") }
                    OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("What happened") }, placeholder = { Text("plug in") })
                    // not something done in the car (a module's log entry, a wake-up): gone, also from later decodes
                    TextButton(onClick = { model.signals.reject(events[number]!!); naming = null }) { Text("Reject this event") }
                }
            },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { model.signals.nameEvent(number, name); naming = null }) { Text("Name them") } },
            // its fields on the plots, from 10 s before to 10 s after it, so what changed shows at a glance
            dismissButton = { TextButton(onClick = { model.plotEvent(events[number]!!); naming = null; onPlots() }) { Text("Plot them") } },
        )
    }
    // named or verified ones start ticked; plain layout guesses only when ticked by hand. What the user changed is kept
    // by message and bits, so a decode that lands while the list is open (Keep decoding) doesn't undo it.
    val flipped = remember { mutableStateMapOf<String, Boolean>() }
    fun isTicked(s: Suggestion) = flipped[model.signals.key(s)] ?: (s.confidence >= SignalState.NAMED)
    fun tick(s: Suggestion, on: Boolean) { flipped[model.signals.key(s)] = on }
    val plain = all.count { it.confidence < SignalState.NAMED }
    val shown = if (showPlain) all else all.filter { it.confidence >= SignalState.NAMED }
    val ticked = shown.filter { isTicked(it) }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = { Text("Decode everything", style = MaterialTheme.typography.titleMedium) },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Hint("Works out the layout of every message that has no DBC entry: fields, counters, checksums, multiplexing. Fields that follow a signal you have already decoded, " +
                    "or that changed only at one of your markers, get a name. These are suggestions: check them before you rely on them.")
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !model.signals.decoding && model.store.frameCount > 0, onClick = { model.signals.decodeEverything() }) { Text(if (all.isEmpty()) "Decode" else "Decode again") }
                    // nothing ticked: the button turns the listed ones down instead
                    if (shown.isNotEmpty()) OutlinedButton(enabled = !model.signals.decoding, onClick = { model.signals.accept(ticked, shown - ticked.toSet()) }) {
                        Text(if (ticked.isEmpty()) "Reject ${shown.size}" else "Add ${ticked.size} to the DBC")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = !model.signals.decoding && model.store.frameCount > 0, onClick = { model.signals.checkCommunity() }) { Text("Check the community DBCs") }
                    // the list as text, to paste into a chat that helps name the fields
                    if (all.isNotEmpty()) TextButton(onClick = {
                        scope.launch {
                            val text = model.signals.report()
                            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share the decode report"))
                        }
                    }) { Text("Share a report") }
                }
                // the selected model names the events; the key is asked for the first time, and can be changed with a long press
                if (events.isNotEmpty()) Text(if (model.claudeStatus == model.askingStatus) model.askingStatus else "Name the events",
                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp).combinedClickable(onLongClick = { keying = true }) { if (!model.hasNamingKey) keying = true else model.nameEvents(events.entries.take(8).associate { it.toPair() }) },
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                if (model.claudeStatus.isNotEmpty() && model.claudeStatus != model.askingStatus) Hint(model.claudeStatus)
                // a live stream: decode again every 15 s as frames come in
                if (model.live.source != LiveSource.NONE) FilterChip(selected = model.signals.keepDecoding, onClick = { model.signals.keepDecoding(!model.signals.keepDecoding) }, label = { Text("Keep decoding while streaming") })
                (model.signals.autoStatus.ifEmpty { if (all.isEmpty()) "" else "${all.size} suggestions, ${all.size - plain} of them with a name or a check behind them" })
                    .let { if (it.isNotEmpty()) Hint(it, Modifier.padding(top = 8.dp)) }
                if (model.signals.decoding) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (plain > 0) FilterChip(selected = showPlain, onClick = { showPlain = !showPlain }, label = { Text("Show the $plain unnamed fields") })
                    // every listed one ticked: untick them all; otherwise tick them all
                    if (shown.isNotEmpty()) AssistChip(onClick = { val on = ticked.size != shown.size; shown.forEach { tick(it, on) } },
                        label = { Text(if (ticked.size == shown.size) "Untick all" else "Tick all") })
                }
                if (events.isNotEmpty() || model.signals.rejectedCount > 0) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((number, fields) in events) AssistChip(onClick = { naming = number }, label = { Text("E$number · ${fields.size} fields · %.0f s".format(seconds(fields[0].at!!)) +
                        (model.claudeNames[fields[0].at!!]?.let { " · ${model.namingLabel}: ${it.first}" } ?: hints[number]?.let { " · $it" }).orEmpty()) })
                    // turned down before: they stay away until asked back
                    if (model.signals.rejectedCount > 0) AssistChip(enabled = !model.signals.decoding, onClick = { model.signals.restoreRejected() }, label = { Text("Bring back ${model.signals.rejectedCount} rejected") })
                }
            }
            items(shown.size) { index ->
                val suggestion = shown[index]
                val signal = suggestion.signal
                Surface(onClick = { suggestion.at?.let { model.trace.cursor = it; model.trace.followLive = false }; onPick(suggestion) }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(isTicked(suggestion), onCheckedChange = { tick(suggestion, it) })
                        BusBadge(suggestion.message.bus)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(hexId(suggestion.message.id), fontFamily = MONO, fontWeight = FontWeight.Bold)
                                Text(signal.name, Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            }
                            Hint("bits ${signal.start}–${signal.start + signal.size - 1}" + (if (signal.muxValue >= 0) " · when the multiplexor is ${signal.muxValue}" else "") + " · " + suggestion.evidence)
                        }
                        Pill("${(suggestion.confidence * 100).toInt()}%")
                    }
                }
            }
        }
    }
}
