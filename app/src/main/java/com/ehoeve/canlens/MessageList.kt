package com.ehoeve.canlens

import androidx.compose.ui.res.stringResource

import androidx.compose.ui.platform.LocalContext
import android.provider.Settings
import android.os.PowerManager
import android.os.Build
import android.content.pm.PackageManager
import android.content.Intent
import android.content.Context
import android.Manifest
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.key
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ehoeve.canlens.core.Dbc
import com.ehoeve.canlens.core.EspImage
import com.ehoeve.canlens.core.InstallSteps
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.delay
import com.ehoeve.canlens.core.FrameStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.withContext
import androidx.core.content.edit
import android.annotation.SuppressLint
import androidx.core.net.toUri
import androidx.compose.runtime.mutableIntStateOf

// ---- message list

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessageList(model: AppModel, onFind: () -> Unit, onAuto: () -> Unit, onOpen: (FrameStore.Message) -> Unit) {
    var filter by remember { mutableStateOf("") }
    var changedOnly by remember { mutableStateOf(false) }
    var showDbcs by remember { mutableStateOf(false) }
    var showLive by remember { mutableStateOf(false) }
    var showSessions by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var openMenu by remember { mutableStateOf(false) }
    val mergeLogs = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.mergeLogs(it) }
    var differentOnly by remember { mutableStateOf(false) }
    val openLogs = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.openLogs(it) }
    val openOther = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.openCompare(it); differentOnly = it.isNotEmpty() }
    val revision = model.revision
    val a = model.trace.markA
    val b = model.trace.markB
    // bits that flipped between the marks and at no other time, for every message
    val activity by produceState<Array<FrameStore.BitActivity?>?>(null, changedOnly, a, b, revision) {
        value = if (changedOnly && a != null && b != null) withContext(Dispatchers.Default) { model.store.bitActivity(minOf(a, b), maxOf(a, b)) } else null
    }
    val dbcs = model.dbc.files.toList()
    val other = model.other
    val mine = model.mine
    // per message, the bits that are not the same in the other log
    val different = remember(other, mine, model.store.messages.size) {
        if (other == null || mine == null) null
        else IntArray(model.store.messages.size) { index -> model.store.messages[index].let { m -> mine.differences(other, m.bus, m.id, m.data.size * 8)?.count { it != 0 } ?: 0 } }
    }
    // copies of a lower bus's messages stay out unless asked for
    val hidden = model.hiddenCopies
    val rows = remember(revision, filter, dbcs, activity, different, differentOnly, hidden) {
        val needle = filter.trim().lowercase()
        val found = activity
        val differing = if (differentOnly) different else null
        model.store.messages.map { it to model.dbc.decoder(it.bus, it.id) }
            .filter { (m, _) -> m !in hidden }
            .filter { (m, d) -> needle.isEmpty() || needle in hexId(m.id).lowercase() || (d != null && (needle in d.name.lowercase() || d.signals.any { s -> needle in s.name.lowercase() })) }
            .filter { (m, _) -> found == null || (found.getOrNull(m.index)?.onlyInside ?: 0) > 0 }
            .filter { (m, _) -> differing == null || (differing.getOrNull(m.index) ?: 0) > 0 }
            .let { list ->
                when {
                    found != null -> list.sortedByDescending { found[it.first.index]!!.onlyInside }
                    differing != null -> list.sortedByDescending { differing.getOrNull(it.first.index) ?: 0 }
                    else -> list.sortedWith(compareBy({ it.first.bus }, { it.first.id }))
                }
            }
    }
    val live = model.live.source != LiveSource.NONE
    val empty = model.store.frameCount == 0L && !live && !model.busy
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold) },
                actions = {
                    if (model.live.recording != null) Pill("REC", RECORDING, Color.White)
                    Spacer(Modifier.width(6.dp))
                    if (live) Pill("LIVE", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                    // a firmware install put away: its progress again
                    if (model.live.install != null && model.live.installHidden) TextButton(onClick = { model.live.installHidden = false }) { Text(if (model.live.commaInstalling) "Installing" else "Install") }
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Settings") }
                },
            )
        },
    ) { padding ->
        if (empty) {
            EmptyState(model.status, Modifier.padding(padding), onOpen = { openLogs.launch(arrayOf("*/*")) }, onLive = { showLive = true }, onDbc = { showDbcs = true }, dbcCount = dbcs.size, session = model.session.current, onSessions = { showSessions = true })
        } else Column(Modifier.padding(padding)) {
            // short labels, so that all of them fit in two rows without scrolling
            FlowRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    AssistChip(onClick = { openMenu = true }, enabled = !model.busy, label = { Text("Open") }, leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(18.dp)) })
                    DropdownMenu(openMenu, { openMenu = false }) {
                        DropdownMenuItem(text = { Text("Open logs") }, onClick = { openMenu = false; openLogs.launch(arrayOf("*/*")) })
                        if (!live) DropdownMenuItem(text = { Text("Add a log to this timeline") }, onClick = { openMenu = false; mergeLogs.launch(arrayOf("*/*")) })
                        if (other == null) DropdownMenuItem(text = { Text("Compare with a log") }, onClick = { openMenu = false; openOther.launch(arrayOf("*/*")) })
                        DropdownMenuItem(text = { Text("Session: ${model.session.current}") }, onClick = { openMenu = false; showSessions = true })
                    }
                }
                if (live) {
                    AssistChip(onClick = { model.live.stop() }, label = { Text("Stop") }, leadingIcon = { Icon(Icons.Default.Close, null, Modifier.size(18.dp)) })
                    FilterChip(selected = model.live.recording != null, onClick = { model.live.setRecording(model.live.recording == null) }, label = { Text("Record") },
                        leadingIcon = { Box(Modifier.size(10.dp).clip(CircleShape).background(RECORDING)) })
                } else AssistChip(onClick = { showLive = true }, label = { Text("Live") }, leadingIcon = { Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp)) })
                AssistChip(onClick = { showDbcs = true }, label = { Text("DBC · ${dbcs.size}") })
                AssistChip(onClick = onFind, label = { Text("Find") }, leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) })
                AssistChip(onClick = onAuto, label = { Text("Decode") })
                FilterChip(selected = changedOnly, onClick = { changedOnly = !changedOnly }, label = { Text("Changed A–B") },
                    leadingIcon = if (changedOnly) ({ Icon(Icons.Default.Check, null, Modifier.size(18.dp)) }) else null)
                CopiesChip(model)
                if (other != null) FilterChip(selected = differentOnly, onClick = { differentOnly = !differentOnly }, label = { Text("Differs from ${model.otherName}", maxLines = 1) },
                    trailingIcon = { Icon(Icons.Default.Close, "Stop comparing", Modifier.size(18.dp).clickable { model.clearCompare(); differentOnly = false }) })
            }
            Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    Hint(model.status, Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                    model.nextPart?.let { from -> if (!model.busy) TextButton(onClick = { model.openLogs(model.logs, from, model.nextSkip) }, Modifier.padding(start = 4.dp)) { Text("Load the next part") } }
                    if (model.busy) {
                        TextButton(onClick = { model.cancelling = true }, Modifier.padding(start = 4.dp)) { Text("Cancel") }
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
            if (changedOnly && (a == null || b == null)) {
                Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.tertiaryContainer) {
                    Text("Set marks A and B around the moment you did something in the car. This lists the messages with bits that changed then and at no other time.",
                        Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            OutlinedTextField(
                filter, { filter = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp), singleLine = true, shape = CircleShape,
                placeholder = { Text("Filter by id, message or signal") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = if (filter.isEmpty()) null else ({ IconButton(onClick = { filter = "" }) { Icon(Icons.Default.Close, "Clear filter") } }),
            )
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(rows, key = { it.first.index }) { (m, decoder) ->
                    Surface(onClick = { onOpen(m) }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Row(Modifier.fillMaxWidth().padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            BusBadge(m.bus)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(hexId(m.id), fontFamily = MONO, fontWeight = FontWeight.Bold)
                                    Text(decoder?.name ?: "", Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                                Text(hexBytes(m.data), fontFamily = MONO, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val onlyInside = activity?.getOrNull(m.index)?.onlyInside
                            val differ = if (differentOnly) different?.getOrNull(m.index) else null
                            if (onlyInside != null) Pill("$onlyInside bits", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                            else if (differ != null) Pill("$differ differ", DIFFERENT, Color.White)
                            else Pill("%.0f Hz".format(m.rate))
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
                        }
                    }
                }
            }
        }
    }
    if (showDbcs) DbcSheet(model) { showDbcs = false }
    if (showLive) LiveSheet(model) { showLive = false }
    if (model.live.install != null && !model.live.installHidden) InstallProgress(model)
    if (showSessions) SessionSheet(model) { showSessions = false }
    if (showSettings) SettingsSheet(model) { showSettings = false }
}

@Composable
private fun EmptyState(status: String, modifier: Modifier, onOpen: () -> Unit, onLive: () -> Unit, onDbc: () -> Unit, dbcCount: Int, session: String, onSessions: () -> Unit) {
    // from the top, not centred: on a tall phone centring leaves a gap under the title
    Column(modifier.fillMaxSize().padding(horizontal = 32.dp).padding(top = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedLogo(Modifier.size(120.dp))
        Text("Read a CAN bus", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))
        Hint("Open rlog, candump, ASC or CSV logs, or stream live from a comma device or a DashKit.", Modifier.padding(bottom = 8.dp))
        Button(onClick = onOpen, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Open logs") }
        FilledTonalButton(onClick = onLive, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("Live stream") }
        OutlinedButton(onClick = onDbc, modifier = Modifier.fillMaxWidth()) { Text(if (dbcCount == 0) "Add a DBC" else "DBC files · $dbcCount") }
        TextButton(onClick = onSessions) { Text("Session: $session") }
        Hint(status, Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun DbcSheet(model: AppModel, onClose: () -> Unit) {
    // per bus: how many of the DBC's messages on it have the frame length the DBC gives them. A DBC for another bus
    // shares ids by chance and mostly gets the lengths wrong: assign it to the bus where it fits.
    val messages = model.store.messages
    val fits = { dbc: Dbc ->
        messages.filter { it.id in dbc.messages && !it.sent }.groupBy { it.bus }.toSortedMap().entries.joinToString("") { (bus, onBus) ->
            "\nBus $bus: ${onBus.count { dbc.messages[it.id]!!.length == it.data.size } * 100 / onBus.size}% of ${onBus.size} fit"
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) model.dbc.open(it) }
    var exporting by remember { mutableIntStateOf(-1) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null && exporting in model.dbc.files.indices) model.dbc.export(exporting, uri)
    }
    // the buses a DBC can be meant for: a comma's echoes (128 and up) and merged recordings are decoded like their source bus
    val buses = (listOf(0, 1, 2, 3) + model.store.messages.map { sourceBus(it.bus) }).distinct().sorted()
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("DBC files", style = MaterialTheme.typography.titleLarge)
            if (model.dbc.files.isEmpty()) Hint("None yet. Add one for all buses, or one per bus.")
            var deleting by remember { mutableStateOf<String?>(null) }
            model.dbc.files.forEachIndexed { index, loaded -> key(loaded.dbc.name) {
                var menu by remember { mutableStateOf(false) }
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(loaded.dbc.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                            Hint("${loaded.dbc.messages.size} messages" + fits(loaded.dbc))
                        }
                        Box {
                            AssistChip(onClick = { menu = true }, label = { Text(if (loaded.bus == ALL_BUSES) "All buses" else "Bus ${loaded.bus}") })
                            DropdownMenu(menu, { menu = false }) {
                                for (bus in listOf(ALL_BUSES) + buses) {
                                    DropdownMenuItem(text = { Text(if (bus == ALL_BUSES) "All buses" else "Bus $bus") }, onClick = { model.dbc.setBus(index, bus); menu = false })
                                }
                            }
                        }
                        IconButton(onClick = { exporting = index; export.launch(loaded.dbc.name) }) { Icon(Icons.Default.Share, "Export ${loaded.dbc.name}") }
                        IconButton(onClick = { deleting = loaded.dbc.name }) { Icon(Icons.Default.Delete, "Remove ${loaded.dbc.name}") }
                    }
                }
            } }
            deleting?.let { name ->
                AlertDialog(
                    onDismissRequest = { deleting = null },
                    title = { Text("Remove $name?") },
                    text = { Text("The app's copy goes, and Undo can't bring it back. The file it was opened from, and the copies in Download/CANLens/dbc/, stay.") },
                    confirmButton = { TextButton(onClick = { model.dbc.files.indexOfFirst { it.dbc.name == name }.takeIf { it >= 0 }?.let(model.dbc::remove); deleting = null }) { Text("Remove") } },
                    dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
                )
            }
            Button(onClick = { open.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("Add DBC") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiveSheet(model: AppModel, onClose: () -> Unit) {
    // A stream keeps going in the background (LiveService): its notification needs permission from Android 13, and
    // Samsung's battery saver stops it unless the app may run unrestricted, which is asked for once.
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val startAndAsk = { start: () -> Unit ->
        start()
        val preferences = context.getSharedPreferences("canlens", Context.MODE_PRIVATE)
        if (!context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) && !preferences.getBoolean("askedBattery", false)) {
            preferences.edit { putBoolean("askedBattery", true) }
            runCatching { context.startActivity(askToIgnoreBatteryOptimizations(context.packageName)) }
        }
        onClose()
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pending?.let(startAndAsk); pending = null }
    val go = { start: () -> Unit ->
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pending = start
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else startAndAsk(start)
    }
    var address by remember { mutableStateOf(model.live.commaAddress) }
    // the sources fit one screen, a tap each; a source's setup and firmware are a page of their own (its gear)
    var page by remember { mutableStateOf(LivePage.SOURCES) }
    BackHandler(page != LivePage.SOURCES) { page = LivePage.SOURCES }
    // a setup page scrolls when it's taller than the screen: the sheet itself stays put then (it bounced with the scroll)
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), sheetGesturesEnabled = page == LivePage.SOURCES) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (page != LivePage.SOURCES) Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { page = LivePage.SOURCES }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                Text(if (page == LivePage.COMMA) "comma" else "DashKit", style = MaterialTheme.typography.titleLarge)
            }
            when (page) {
                LivePage.SOURCES -> {
                    Text("Live stream", style = MaterialTheme.typography.titleLarge)
                    // GPS needs precise location; motion, heading, light and pressure need nothing, so the sensors stay on either way.
                    // Android 12 and up ignore a request for precise location without approximate in it.
                    var gpsNote by remember { mutableStateOf<String?>(null) }
                    val location = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                        gpsNote = when {
                            granted[Manifest.permission.ACCESS_FINE_LOCATION] == true -> null
                            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true -> "Approximate location only: no GPS speed. Allow precise location for it."
                            else -> "No location access: no GPS speed. The other sensors still work."
                        }
                    }
                    Row(Modifier.fillMaxWidth().toggleable(model.live.phoneSensors, role = Role.Switch) {
                        model.live.phoneSensors = it
                        if (it && context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                            location.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Add the phone's sensors")
                            Hint("GPS speed, motion, heading, light and pressure as bus 9")
                        }
                        Switch(model.live.phoneSensors, null)
                    }
                    if (model.live.phoneSensors) gpsNote?.let { Hint(it) }
                    Row(Modifier.fillMaxWidth().toggleable(model.live.autoRecord, role = Role.Switch) { model.live.autoRecord = it }, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Record when a stream starts")
                            Hint("Each stream goes to its own file in Download/CANLens; stop it with Record")
                        }
                        Switch(model.live.autoRecord, null)
                    }
                    SourceRow("comma over Wi-Fi", address.trim().ifEmpty { "Found on this phone's Wi-Fi or hotspot" }, { go { model.live.startComma(address) } }) { page = LivePage.COMMA }
                    SourceRow("DashKit over USB", "Its USB-C port plugged into this phone", { go { model.live.startDashKit() } }) { page = LivePage.DASHKIT }
                }
                LivePage.COMMA -> {
                    OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("IP address") },
                        placeholder = { Text("Found automatically") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    Hint("Can stay empty: the app finds the comma on this phone's Wi-Fi or hotspot, also after its address changed. The comma must run cereal's bridge. All of its buses are streamed.")
                    Button(onClick = { go { model.live.startComma(address) } }, modifier = Modifier.fillMaxWidth()) { Text("Connect to comma") }
                    CommaFirmware(model, address, onClose)
                }
                LivePage.DASHKIT -> {
                    SectionTitle("Over USB")
                    val usbFirmware = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) { model.live.flash(it); onClose() } }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { model.live.restartDashKit(); onClose() }, modifier = Modifier.weight(1f)) { Text("Restart") }
                        OutlinedButton(onClick = { usbFirmware.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("Install firmware") }
                    }
                    Hint("Restart works whatever its firmware is doing; it keeps its settings.")
                }
            }
        }
    }
}

private enum class LivePage { SOURCES, COMMA, DASHKIT }

/**
 * The comma install's steps as they go ([InstallContent]). Keeps the screen on while shown. Hide puts it away while the
 * install goes on (its notification still shows it); Close, once it ended, clears it. Share log sends everything.
 */
@Composable
private fun InstallProgress(model: AppModel) {
    val snap = model.live.install ?: return
    val app = model.live.installApp
    val view = LocalView.current
    DisposableEffect(view) { view.keepScreenOn = true; onDispose { view.keepScreenOn = false } }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(snap.finished) {
        now = System.currentTimeMillis()
        while (!snap.finished) { delay(500); now = System.currentTimeMillis() }
    }
    val close = { if (snap.finished) model.live.clearInstall() else model.live.hideInstall() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(when { !snap.finished -> "Installing DashKit firmware"; snap.failed == null -> "DashKit firmware installed"; else -> "Install stopped" }) },
        text = { InstallContent(snap, app, now) },
        confirmButton = { TextButton(onClick = close) { Text(if (snap.finished) "Close" else "Hide") } },
        dismissButton = {
            val context = LocalContext.current
            if (snap.log.isNotEmpty() || snap.finished) TextButton(onClick = {
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, installReport(snap, app)), "Share the install log"))
            }) { Text("Share log") }
        },
    )
}

/**
 * Each step as a mark (spinner, check, cross), its title, one short line and its time; the DashKit's own lines for a
 * step stay folded under *Details*, open only on the step that failed. Once it ended, the install in one line.
 */
@Composable
internal fun InstallContent(snap: InstallSteps.Snapshot, app: EspImage.App?, now: Long) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if ((!snap.finished || snap.failed != null) && app != null) Hint("${app.project} ${app.version}".trim())
        for (row in snap.rows) InstallStepRow(row, snap, now)
        val summary = snap.summary(app?.version.orEmpty())
        if (summary != null) Text(summary, style = MaterialTheme.typography.bodyMedium)
        else Hint("Goes on with the screen off or the app in the background; its notification shows how far it got.")
    }
}

/** One step: its mark, title and time, its one line, the upload's bar while it runs, and its DashKit lines folded. */
@Composable
private fun InstallStepRow(row: InstallSteps.Row, snap: InstallSteps.Snapshot, now: Long) {
    val failed = row.state == InstallSteps.State.FAILED
    val pending = row.state == InstallSteps.State.PENDING
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            when (row.state) {
                InstallSteps.State.ACTIVE -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                InstallSteps.State.DONE -> Icon(Icons.Default.Check, "Done", tint = MaterialTheme.colorScheme.primary)
                InstallSteps.State.FAILED -> Icon(Icons.Default.Close, "Failed", tint = MaterialTheme.colorScheme.error)
                InstallSteps.State.PENDING -> Box(Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.outlineVariant))
            }
        }
        Column(Modifier.weight(1f)) {
            Row {
                Text(row.step.title, Modifier.weight(1f), color = if (pending) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                if (!pending) Text("%.1f s".format(row.elapsedMs(now) / 1000.0), fontFamily = MONO, style = MaterialTheme.typography.bodySmall)
            }
            // short; a failure says all of why, and a running step's news ("Stopped at …") gets a second line
            if (row.detail.isNotEmpty()) Text(row.detail, style = MaterialTheme.typography.bodySmall, maxLines = if (failed) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            // while it runs, and where it stopped when it failed
            if (row.step == InstallSteps.Step.UPLOAD && (row.state == InstallSteps.State.ACTIVE || failed) && snap.total > 0) {
                LinearProgressIndicator(progress = { snap.fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                Text("${snap.sent / 1024} / ${snap.total / 1024} KiB · ${(snap.fraction * 100).toInt()} %", fontFamily = MONO, style = MaterialTheme.typography.bodySmall)
            }
            // folded like the Bluetooth link log in the Send sheet
            val lines = snap.log(row.step)
            if (lines.isNotEmpty()) {
                var open by remember(row.step, failed) { mutableStateOf(failed) }
                TextButton(onClick = { open = !open }) { Text((if (open) "Hide" else "Show") + " details (${lines.size})") }
                if (open) Text(lines.takeLast(INSTALL_LOG_SHOWN).joinToString("\n"), fontFamily = MONO, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private const val INSTALL_LOG_SHOWN = 8

/** The install as text: the firmware, each step with its state, time and detail, then the DashKit's log by step. */
private fun installReport(snap: InstallSteps.Snapshot, app: EspImage.App?): String = buildString {
    if (app != null) appendLine("${app.project} ${app.version}, built ${app.build}".trim())
    snap.summary(app?.version.orEmpty())?.let { appendLine(it) }
    for (row in snap.rows) {
        val time = if (row.state == InstallSteps.State.PENDING) "" else " (%.1f s)".format(row.elapsedMs(System.currentTimeMillis()) / 1000.0)
        appendLine("${row.state.name.lowercase()}: ${row.step.title}$time${if (row.detail.isNotEmpty()) " - ${row.detail}" else ""}")
    }
    if (snap.total > 0) appendLine("Upload: ${snap.sent} of ${snap.total} bytes, ${(snap.bytesPerSecond / 1024).toInt()} KiB/s")
    for (fact in snap.facts) appendLine(fact)
    var step: InstallSteps.Step? = null
    for ((at, line) in snap.log) {
        if (at != step) { appendLine(); appendLine("DashKit log, ${at.title}:"); step = at }
        appendLine(line)
    }
}

/** A firmware file picked for the comma install: the image and what it says it is, or why it can't go. */
private class PickedFirmware(val image: ByteArray, val app: EspImage.App?, val problem: String?)

/**
 * Installs DashKit firmware through the comma it is plugged into (dashkitd's install port), with the comma's install
 * token, at the address above (or where it was found last); no live stream needed.
 */
@Composable
private fun CommaFirmware(model: AppModel, address: String, onClose: () -> Unit) {
    SectionTitle("DashKit firmware through the comma")
    var token by remember { mutableStateOf(model.commaInstallToken) }
    OutlinedTextField(token, { token = it.trim(); model.commaInstallToken = token }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Install token") },
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    Hint("On the comma: cat /data/tools/dashkit-ota-token. Kept encrypted on this phone.")
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<PickedFirmware?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            picked = withContext(Dispatchers.IO) {
                runCatching {
                    // a firmware file is at most a slot (2 MiB); a bigger file is read only far enough to say so
                    val image = (model.getApplication<android.app.Application>().contentResolver.openInputStream(uri) ?: throw java.io.IOException("can't read the file"))
                        .use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(64 * 1024)
                            while (out.size() <= EspImage.SLOT_BYTES) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                            out.toByteArray()
                        }
                    PickedFirmware(image, EspImage.app(image), EspImage.problem(image))
                }.getOrElse { PickedFirmware(ByteArray(0), null, it.message ?: "can't read the file") }
            }
        }
    }
    OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = !model.live.commaInstalling && token.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
        Text(if (model.live.commaInstalling) "Installing through the comma" else "Install firmware through the comma")
    }
    Hint("The app-only .bin; no live stream needed. Works while driving: openpilot's lane-change check goes without the DashKit's lanes for about a minute.")
    picked?.let { p ->
        val app = p.app
        val blocked = p.problem
        AlertDialog(
            onDismissRequest = { picked = null },
            title = { Text(if (blocked == null) "Install this firmware?" else "Can't install") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (blocked != null) Text(blocked.replaceFirstChar { it.uppercase() })
                    if (app != null) {
                        Text("${app.project.ifEmpty { "(no project name)" }} ${app.version}")
                        Hint("Built ${app.build} · ${p.image.size / 1024} KiB · sha256 ${EspImage.sha256(p.image).take(12)}")
                    }
                    if (blocked == null) Text("The DashKit restarts; if the new firmware doesn't start, it goes back to the one it runs now. " +
                        "Until it's back (about a minute), openpilot has no DAS_lanes from it, so its lane-change check holds lane changes back.")
                }
            },
            confirmButton = {
                if (blocked == null && app != null) TextButton(onClick = {
                    model.commaInstallToken = token
                    model.live.flashThroughComma(p.image, app, token, address)
                    picked = null
                    onClose()
                }) { Text("Install") }
            },
            dismissButton = { TextButton(onClick = { picked = null }) { Text(if (blocked == null) "Cancel" else "Close") } },
        )
    }
}

/** A live source: tap to connect; its gear opens its setup. */
@Composable
private fun SourceRow(title: String, detail: String, onConnect: () -> Unit, onSetup: () -> Unit) {
    Surface(onClick = onConnect, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Hint(detail)
            }
            IconButton(onClick = onSetup) { Icon(Icons.Default.Settings, "Set up $title") }
        }
    }
}

// ---- time cursor and A/B marks

@Composable
fun TimeBar(model: AppModel, modifier: Modifier = Modifier) {
    model.revision
    val first = seconds(model.store.firstTime)
    val last = seconds(model.store.lastTime)
    if (model.store.frameCount == 0L || last <= first) return
    val cursor = seconds(model.trace.cursorNow).coerceIn(first, last)
    var pending by remember { mutableStateOf<PendingMarker?>(null) }
    var showMarkers by remember { mutableStateOf(false) }
    pending?.let { marker -> MarkerDialog(model, marker) { pending = null } }
    if (showMarkers) MarkerSheet(model) { showMarkers = false }
    var showGuided by remember { mutableStateOf(false) }
    var showFirmware by remember { mutableStateOf(false) }
    if (showFirmware) FirmwareSheet(model) { showFirmware = false }
    var showComma by remember { mutableStateOf(false) }
    if (showComma) CommaSheet(model) { showComma = false }
    if (showGuided) ModalBottomSheet(onDismissRequest = { showGuided = false }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Guided test", style = MaterialTheme.typography.titleLarge)
            Hint("The phone says each step out loud and drops a marker for it, then runs the test once more. It records while it runs. Park first, and have someone else do the steps if you are driving.")
            // charging steps take their time: 15 s each
            fun run(name: String, steps: List<Pair<String, String>>) { showGuided = false; model.live.setRecording(true); model.guided.start(name, steps, if (name == "Charging") 15 else 4) }
            for ((name, steps) in GuidedTest.SCRIPTS) Surface(onClick = { run(name, steps) }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Hint(steps.joinToString(", ") { it.second } + " · about ${steps.size * 2 * (if (name == "Charging") 17 else 6) / 60 + 1} min")
                }
            }
            // the user's own test, kept between runs of the app
            var own by remember { mutableStateOf(model.customTest) }
            OutlinedTextField(own, { own = it; model.customTest = it }, Modifier.fillMaxWidth(), minLines = 3, label = { Text("Your own test: a step per line") },
                placeholder = { Text("sunroof open\nsunroof closed") }, supportingText = { Text("End a step in on/off, open/closed, in/out or up/down and Decode pairs the two.") })
            Button(enabled = GuidedTest.custom(own).isNotEmpty(), onClick = { run("Your", GuidedTest.custom(own)) }, modifier = Modifier.fillMaxWidth()) { Text("Run your test") }
        }
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
        Column(modifier.padding(horizontal = 16.dp).padding(top = 8.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.width(92.dp)) {
                    Text("%.2f s".format(cursor), fontFamily = MONO, style = MaterialTheme.typography.titleMedium)
                    model.store.clock(model.trace.cursorNow)?.let { Text(it, fontFamily = MONO, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                FilterChip(selected = model.trace.markA != null, onClick = { model.trace.markA = model.trace.cursorNow }, label = { Text(model.trace.markA?.let { "A  %.2f".format(seconds(it)) } ?: "Mark A") })
                FilterChip(selected = model.trace.markB != null, onClick = { model.trace.markB = model.trace.cursorNow }, label = { Text(model.trace.markB?.let { "B  %.2f".format(seconds(it)) } ?: "Mark B") })
                if (model.trace.markA != null || model.trace.markB != null) IconButton(onClick = { model.trace.markA = null; model.trace.markB = null }) { Icon(Icons.Default.Close, "Clear marks") }
                if (model.live.source != LiveSource.NONE && !model.trace.followLive) AssistChip(onClick = { model.trace.followLive = true }, label = { Text("Now") })
                AssistChip(onClick = { pending = model.beginMarker(atCursor = true) }, label = { Text("Marker") }, leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(18.dp)) })
                if (model.live.source != LiveSource.NONE) FilterChip(selected = model.live.recording != null, onClick = { model.live.setRecording(model.live.recording == null) }, label = { Text("Record") },
                    leadingIcon = { Box(Modifier.size(10.dp).clip(CircleShape).background(RECORDING)) })
                if (model.trace.markers.isNotEmpty()) AssistChip(onClick = { showMarkers = true }, label = { Text("Markers · ${model.trace.markers.size}") })
                if (model.live.source != LiveSource.NONE) {
                    val running = model.guided.running
                    if (running != null) AssistChip(onClick = { model.guided.stop() }, label = { Text("Stop · $running") }, leadingIcon = { Icon(Icons.Default.Close, null, Modifier.size(18.dp)) })
                    else AssistChip(onClick = { showGuided = true }, label = { Text("Guided test") })
                    if (model.live.source == LiveSource.DASHKIT) AssistChip(onClick = { showFirmware = true }, label = { Text("Firmware") })
                    if (model.live.source == LiveSource.COMMA) {
                        AssistChip(onClick = { showComma = true }, label = { Text("comma") })
                        if (model.live.commaDashKit?.build?.isNotEmpty() == true) AssistChip(onClick = { showFirmware = true }, label = { Text("DashKit") })
                    }
                }
            }
            Slider(cursor, { model.trace.cursor = ticks(it); model.trace.followLive = false }, valueRange = first..last)
        }
    }
}

/**
 * The system's "let it run in the background?" prompt for this app. Play's policy limits this request to apps whose core
 * function needs it; CANLens records the car's bus for as long as a drive lasts with the screen off, and is not on Play.
 */
@SuppressLint("BatteryLife")
private fun askToIgnoreBatteryOptimizations(packageName: String) =
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())

/** Shows the messages that only copy a lower bus ([AppModel.copies]), hidden until it is on; nothing when there are none. */
@Composable
fun CopiesChip(model: AppModel, modifier: Modifier = Modifier) {
    val count = model.copies.size
    if (count > 0) FilterChip(selected = model.showCopies, onClick = { model.showCopies = !model.showCopies }, label = { Text("Show copies ($count)") }, modifier = modifier,
        leadingIcon = if (model.showCopies) ({ Icon(Icons.Default.Check, null, Modifier.size(18.dp)) }) else null)
}
