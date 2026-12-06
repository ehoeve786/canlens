package com.ehoeve.canlens

import com.ehoeve.canlens.core.DashKitStatus
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import android.os.Build
import android.Manifest
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ehoeve.canlens.core.DashKitLine
import com.ehoeve.canlens.core.FrameStore
import com.ehoeve.canlens.core.LinkLog
import com.ehoeve.canlens.core.TxGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sending frames through a DashKit, on USB or over Bluetooth. The firmware decides when a frame may go on the bus (right after the car's
 * own frame of that id, or not at all); this decides whether to ask: only while armed, never once a CAN controller
 * reports trouble, and changing bits at random only in Park and never in a message that steers, brakes or drives.
 * A single frame the user sends (Send once) is held to the same rules, but as a question: a message that steers,
 * brakes or drives, one no DBC names, or the car not in Park asks for a second confirmation ([sendOnceWarning]).
 */
class TxState(context: Context, private val store: FrameStore, private val scope: CoroutineScope, private val live: LiveState, private val dbc: DbcState) {
    /** Bluetooth to the DashKit, for when its USB port is the comma 3X's; what it last said about connecting. */
    var bleState by mutableStateOf(""); private set
    private val ble = DashKitBle(context) { bleState = it }
    private var bleClock: Job? = null

    /** The DashKit on USB if that is the live source, else Bluetooth once connected. */
    private val link: TxLink? get() = live.dashKit ?: ble.takeIf { it.connected }
    /** The link that was armed: a different one (USB started, Bluetooth dropped) is not armed until armed itself. */
    private var armedLink: TxLink? = null
    val linked: Boolean get() = link != null
    val status: DashKitStatus? get() = link?.status
    /** Lines the current link couldn't hand to the DashKit. */
    val failedWrites: Long get() = link?.failedWrites ?: 0

    /** The app is out of view; [reopen]: the Bluetooth link was closed for that and opens again on return. */
    private var away = false
    private var reopen = false

    fun connectBle() {
        ble.open()
        bleClock?.cancel()
        // only while a link is open or opening: one that ended leaves nothing waking the phone every second
        bleClock = scope.launch { while (isActive && ble.isOpen) { delay(1000); ble.everySecond() } }
    }

    /**
     * The app left the screen ([gone]) or came back. Out of view the Bluetooth link closes, unless something is being
     * sent over it (then it closes when that ends): a link left open keeps the radio and a once-a-second read going.
     * It opens again on return; arming does not carry over.
     */
    fun away(gone: Boolean) {
        away = gone
        if (gone) closeWhileAway()
        else if (reopen) { reopen = false; runCatching { connectBle() } }
    }

    private fun closeWhileAway() {
        if (away && running == null && ble.isOpen) { reopen = true; dropBle(AWAY) }
    }

    fun close() { stop(); dropBle() }

    private fun dropBle(why: String? = null) { bleClock?.cancel(); bleClock = null; ble.close(why) }

    /** The Bluetooth link's last steps, oldest first. */
    val bleSteps: LinkLog get() = ble.steps

    /** The GATT status of the last write the DashKit refused over Bluetooth, 0 if none. */
    val bleRefusal: Int get() = ble.lastRefusal

    /** What is being sent over time, for the button that stops it; null when nothing is. */
    var running by mutableStateOf<String?>(null); private set
    var note by mutableStateOf(""); private set
    private var job: Job? = null

    val armed: Boolean get() = link.let { it != null && it.armed && it === armedLink }

    /** Arms the current link; disarming disarms every link, USB and Bluetooth, whichever was armed. */
    fun arm(on: Boolean) {
        if (!on) {
            stop()
            for (kit in listOfNotNull(live.dashKit, ble.takeIf { it.connected })) { kit.send(DashKitLine.DISARM); kit.armed = false }
            armedLink = null
            note = ""
            return
        }
        val kit = link ?: return
        kit.send(DashKitLine.ARM)
        kit.armed = true
        armedLink = kit
        note = "Armed. The DashKit watches the bus for two seconds before it sends anything."
    }

    /** Asks for one frame; false when it can't be asked for (not armed, bus trouble, or not a frame the DashKit sends). */
    fun send(bus: Int, id: Int, data: ByteArray): Boolean {
        val kit = link
        if (kit != null && kit !== armedLink && armedLink != null) arm(false)  // the link changed under an armed send: disarm everything
        val line = DashKitLine.transmit(bus, id, data)
        val problem = when {
            kit == null -> "The DashKit is not connected"
            !armed -> "Arm transmitting first"
            kit.status.unhealthy -> "Stopped: a CAN controller of the DashKit reports bus errors, or hasn't reported yet"
            line == null -> "Only standard ids with 1 to 8 bytes on bus 0 or 1 can be sent"
            else -> null
        }
        if (problem != null) { note = problem; return false }
        kit!!.send(line!!)
        return true
    }

    fun stop() { job?.cancel(); job = null; running = null }

    private fun start(what: String, steps: suspend CoroutineScope.() -> Unit) {
        stop()
        running = what
        job = scope.launch {
            steps()
            running = null
            closeWhileAway()
        }
    }

    /** Sends one frame of [message] if [refusal] allows it now; false (with the reason in [note]) when it doesn't. */
    private fun sendGated(bus: Int, message: FrameStore.Message, data: ByteArray, what: String): Boolean {
        val refusal = refusal(message, bus)
        if (refusal != null) { note = "$what $refusal"; return false }
        return send(bus, message.id, data)
    }

    /** The same frame every [periodMs], while [refusal] allows it. */
    fun repeatFrame(bus: Int, message: FrameStore.Message, data: ByteArray, periodMs: Long) = start("Repeating ${hexId(message.id)}") {
        while (isActive && sendGated(bus, message, data, "Repeating stopped:")) delay(periodMs.coerceAtLeast(10))
    }

    /** [message]'s frames between two times again, spaced as they were recorded. */
    fun replay(bus: Int, message: FrameStore.Message, fromTime: Int, toTime: Int) = start("Replaying ${hexId(message.id)}") {
        val frames = withContext(Dispatchers.Default) { store.payloads(message) }
        var last = -1
        for (i in 0 until frames.size) {
            val time = frames.times[i]
            if (time < fromTime || time > toTime) continue
            if (last >= 0) delay((time - last) / 10L)
            last = time
            if (!isActive || !sendGated(bus, message, frames.data.copyOfRange(i * frames.length, (i + 1) * frames.length), "Replay stopped:")) break
        }
    }

    /** The DashKit's bus [message] was seen on (0 chassis, 1 vehicle), null if the DashKit isn't on it. */
    fun kitBus(message: FrameStore.Message): Int? = TxGuard.kitBus(message.bus, dbc.dashKitLayout)

    /** Why [message]'s frames can't be walked, repeated or replayed on [bus] right now; null when they can ([TxGuard.refusal]). */
    /** A live stream is open and frames come in. */
    val streaming: Boolean get() = live.source != LiveSource.NONE && live.flowing

    /** Whether the stream's gear signal says Park; null when no loaded DBC decodes one ([TxGuard.inPark]). */
    fun inPark(): Boolean? = TxGuard.inPark(store) { dbc.decoder(it.bus, it.id) }

    /** What to confirm before Send once sends a frame of [message]; null when nothing ([TxGuard.sendOnceWarning]). */
    fun sendOnceWarning(message: FrameStore.Message): String? = TxGuard.sendOnceWarning(
        dbc.decoder(message.bus, message.id)?.name, streaming, TxGuard.inPark(store) { dbc.decoder(it.bus, it.id) },
    )

    fun refusal(message: FrameStore.Message, bus: Int): String? = TxGuard.refusal(
        kitBus(message), bus, dbc.decoder(message.bus, message.id)?.name, streaming,
        TxGuard.inPark(store) { dbc.decoder(it.bus, it.id) },
    )

    /** Flips one bit of [base] after the other, each for half a second, and ends on [base]. Stops when the car leaves Park. */
    fun walkBits(bus: Int, message: FrameStore.Message, base: ByteArray) = start("Walking the bits of ${hexId(message.id)}") {
        for (bit in 0 until base.size * 8) {
            val changed = base.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (1 shl bit % 8)).toByte() }
            repeat(5) {
                if (!isActive || !sendGated(bus, message, changed, "Stopped at bit $bit:")) return@start
                delay(100)
            }
            note = "Bit $bit of ${base.size * 8} done"
        }
        sendGated(bus, message, base, "The frame as it was not sent back:")
    }

    private companion object {
        /** What the Bluetooth state says once the link is closed for the app leaving the screen. */
        const val AWAY = "Closed while CANLens is out of view; it reconnects when you return"
    }
}

/** Sends [message], as it is at the cursor or as typed, through the DashKit. */
@Composable
fun TxSheet(model: AppModel, message: FrameStore.Message, frame: ByteArray?, onClose: () -> Unit) {
    val tx = model.tx
    var bus by remember { mutableIntStateOf(tx.kitBus(message) ?: 1) }
    var hex by remember { mutableStateOf(hexBytes(frame ?: message.data)) }
    var edited by remember { mutableStateOf(false) }
    var period by remember { mutableStateOf("100") }
    var confirming by remember { mutableStateOf<String?>(null) }
    /** Send once's frame and why it needs a second yes, while that is asked. */
    var sending by remember { mutableStateOf<Pair<ByteArray, String>?>(null) }
    var linkLog by remember { mutableStateOf(false) }
    // the DashKit reports once a second: look again as often
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) tx.connectBle() }
    val tick by produceState(0) { while (true) { delay(500); value++ } }
    // live and not typed in: the car's latest frame, so what is sent doesn't undo what changed since the sheet opened
    val following = !edited && tx.streaming
    val shown = if (following && tick >= 0) hexBytes(message.data) else hex
    val data = remember(shown) { shown.filterNot { it.isWhitespace() }.takeIf { HEX_BYTES.matches(it) }?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray() }
    /** The frame to send now: the car's latest one, read at the tap, while [following]. */
    fun current() = if (following) message.data else data!!
    val a = model.trace.markA
    val b = model.trace.markB
    val refusal = remember(tick, message, bus) { tx.refusal(message, bus) }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Send ${hexId(message.id)}", style = MaterialTheme.typography.titleLarge)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(tx.armed && tick >= 0, { if (it) confirming = "arm" else tx.arm(false) })
                Hint("Armed to transmit on the car's bus", Modifier.padding(start = 10.dp))
            }
            if (!tx.linked) {
                Button(onClick = { if (Build.VERSION.SDK_INT >= 31) permission.launch(Manifest.permission.BLUETOOTH_CONNECT) else tx.connectBle() }, modifier = Modifier.fillMaxWidth()) { Text("Connect to the DashKit over Bluetooth") }
                Hint(tx.bleState.ifEmpty { "The DashKit must run the canpilot-link firmware and be paired with this phone through DashPilot. Its USB port can stay on the comma 3X." })
            }
            val status = tx.status
            if (status != null && tick >= 0) {
                Hint((if (status.armed) "DashKit armed" else "DashKit NOT armed") + (if (tx.bleRefusal != 0) " · a write was refused (${tx.bleRefusal})" else "") +
                    (if (tx.failedWrites > 0) " · ${tx.failedWrites} lines not delivered" else "") +
                    "\nSent ${status.sent} · refused ${status.refused} · no safe moment ${status.expired}" + status.buses.withIndex().joinToString("") { (index, health) ->
                    if (health == null) "\nBus $index: no report yet" else "\nBus $index errors: transmit ${health.transmitErrors}, receive ${health.receiveErrors}" + if (health.inTrouble) " · IN TROUBLE" else ""
                })
            }
            val steps = tx.bleSteps
            if (steps.added > 0 && tick >= 0) {
                TextButton(onClick = { linkLog = !linkLog }) { Text((if (linkLog) "Hide" else "Show") + " the Bluetooth link log (${steps.steps().size})") }
                if (linkLog) Text(steps.lines().joinToString("\n"), style = MaterialTheme.typography.bodySmall, fontFamily = MONO)
            }
            if (tx.note.isNotEmpty()) Text(tx.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Hint("DashKit bus")
                for (choice in 0..1) FilterChip(selected = bus == choice, onClick = { bus = choice }, label = { Text(if (choice == 0) "0 chassis" else "1 vehicle") })
            }
            OutlinedTextField(shown, { hex = it; edited = true }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(if (following) "Data, hex: the car's latest, until you edit it" else "Data, hex") }, isError = data == null, textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = MONO))
            Hint("Sent as written: a counter or checksum in it is not updated, so a module that checks them ignores the frame. The DashKit sends an id the car also sends only right after the car's own frame, and gives up if no such moment comes.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = tx.armed && data != null, onClick = {
                    // the frame as it is at the tap; sent at once only when nothing about it wants a second yes
                    val frame = current()
                    val warning = tx.sendOnceWarning(message)
                    if (warning == null) tx.send(bus, message.id, frame) else sending = frame to warning
                }) { Text("Send once") }
                OutlinedTextField(period, { period = it }, Modifier.width(96.dp), singleLine = true, label = { Text("ms") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedButton(enabled = tx.armed && data != null && period.toLongOrNull() != null && refusal == null, onClick = { tx.repeatFrame(bus, message, current(), period.toLong()) }) { Text("Repeat") }
            }
            if (a != null && b != null) OutlinedButton(enabled = tx.armed && refusal == null, onClick = { tx.replay(bus, message, minOf(a, b), maxOf(a, b)) }, modifier = Modifier.fillMaxWidth()) { Text("Replay its frames between A and B") }
            OutlinedButton(enabled = tx.armed && data != null && refusal == null, onClick = { confirming = "walk" }, modifier = Modifier.fillMaxWidth()) { Text("Flip each bit in turn") }
            if (refusal != null) Hint(refusal)
            tx.running?.let { what -> Button(onClick = { tx.stop() }, modifier = Modifier.fillMaxWidth()) { Text("Stop: $what") } }
        }
    }
    sending?.let { (frame, warning) ->
        AlertDialog(
            onDismissRequest = { sending = null },
            title = { Text("Send this frame anyway?") },
            text = { Text("$warning Send it only if you know what it does, with the car parked.") },
            confirmButton = { TextButton(onClick = { tx.send(bus, message.id, frame); sending = null }) { Text("Send") } },
            dismissButton = { TextButton(onClick = { sending = null }) { Text("Cancel") } },
        )
    }
    confirming?.let { what ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text(if (what == "arm") "Transmit on the car's bus?" else "Flip the bits of this message?") },
            text = {
                Text(if (what == "arm") "Frames you send reach the car's modules and can make it do things, or raise faults that stay until it sleeps. Send only what you understand, with the car parked."
                else "Each bit is flipped for half a second, on the car, in Park. A module that acts on this message will act on the changed values. It stops when the car leaves Park or the DashKit reports bus errors.")
            },
            confirmButton = { TextButton(onClick = { if (what == "arm") tx.arm(true) else if (data != null) tx.walkBits(bus, message, current()); confirming = null }) { Text(if (what == "arm") "Arm" else "Start") } },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text("Cancel") } },
        )
    }
}

/** Whole bytes of hex digits, nothing else ("-1" and "+f" are not bytes). */
private val HEX_BYTES = Regex("([0-9a-fA-F]{2})+")
