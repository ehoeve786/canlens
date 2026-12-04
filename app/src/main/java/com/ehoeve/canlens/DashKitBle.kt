package com.ehoeve.canlens

import android.annotation.SuppressLint
import androidx.core.content.edit
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ehoeve.canlens.core.DashKitLine
import com.ehoeve.canlens.core.DashKitStatus
import com.ehoeve.canlens.core.LinkLog
import java.io.Closeable
import java.util.UUID

/** A way to ask a DashKit to transmit: its USB port or Bluetooth. */
interface TxLink {
    val status: DashKitStatus
    /** While true the firmware is kept armed; it disarms itself two seconds after this stops. */
    var armed: Boolean
    /** Queues a line of [DashKitLine]. */
    fun send(line: String)
    /** Lines that couldn't be handed to the DashKit (the write failed or got no answer): dropped, not sent. */
    val failedWrites: Long
}

/**
 * The DashKit's transmit service over Bluetooth LE, for when its USB port belongs to the comma 3X. The phone is
 * already bonded with the DashKit through DashPilot; this opens its own GATT client on that bond, writes transmit
 * lines and reads the status back. It subscribes to nothing and writes no filter, so DashPilot's stream is untouched.
 * Needs BLUETOOTH_CONNECT on Android 12 and later; the caller asks for it. The DashKit is the paired device it last
 * connected to, by its address; the first time, the paired device named [NAME]. [onState] is called on the main thread.
 */
@SuppressLint("MissingPermission")
class DashKitBle(private val context: Context, private val onState: (String) -> Unit) : TxLink, Closeable {
    override val status = DashKitStatus()
    @Volatile override var armed = false
    @Volatile var connected = false; private set
    /** Connecting or connected: a GATT client is open. */
    val isOpen: Boolean get() = gatt != null
    /** The last status read as it came, and the last write the DashKit refused (GATT status), for troubleshooting. */
    @Volatile var lastRead: String? = null; private set
    @Volatile var lastRefusal = 0; private set
    @Volatile override var failedWrites = 0L; private set

    // set by Android's Bluetooth threads, read by the screen's and the stream's
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var transmit: BluetoothGattCharacteristic? = null
    @Volatile private var control: BluetoothGattCharacteristic? = null
    /** GATT does one thing at a time: what waits its turn, and whether something is under way. */
    private val waiting = ArrayDeque<() -> Boolean>()
    private var busy = false
    /** Counts the steps started (under [waiting]'s lock): a step's timeout only ends that step, not one after it. */
    private var step = 0
    private val main = Handler(Looper.getMainLooper())
    private val preferences = context.getSharedPreferences("canlens", Context.MODE_PRIVATE)

    private fun state(text: String) { log(text); main.post { onState(text) } }
    /** The last link steps, for the Send sheet and the local API's /ble: logcat may not show an app's lines. */
    val steps = LinkLog(STEPS)
    /** Every step of the link: in [steps], and in logcat under [TAG] at WARN, which some phones still show for a release app. */
    private fun log(text: String) { steps.add(text); Log.w(TAG, text) }
    /** The connecting step under way, for the message when connecting stalls. */
    @Volatile private var stage = ""
    private var seconds = 0
    private var refreshed = false

    /** Starts connecting to the bonded DashKit; the result arrives through [onState]. */
    fun open() {
        close()
        refreshed = false
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        // the one connected to before, by its address (another paired device may also be called DashKit); else by name
        val known = preferences.getString(ADDRESS, null)
        val device = runCatching {
            val bonded = adapter?.bondedDevices.orEmpty()
            bonded.firstOrNull { it.address == known } ?: bonded.firstOrNull { it.name == NAME }
        }.getOrNull()
        if (adapter == null || !adapter.isEnabled || device == null) {
            state(if (adapter?.isEnabled != true) "Bluetooth is off" else "No paired DashKit. Pair it in DashPilot first.")
            return
        }
        state("Connecting to the DashKit")
        // the link up before this client opens: another app (DashPilot) holds it, and the DashKit may not answer this one
        val shared = runCatching { manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED }.getOrDefault(false)
        log("connectGatt to …${device.address.takeLast(5)} (LE, autoConnect off), link already up: $shared")
        stage = "the link"
        val opened = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        gatt = opened
        if (opened == null) { state("Android refused to open a Bluetooth client"); return }
        // a step whose answer never comes would leave "Connecting" up for good: give up, say where, and close
        main.postAtTime({
            if (!connected && gatt === opened) {
                state(if (shared) "The DashKit didn't answer CANLens (no answer to $stage) while another app holds its Bluetooth link, likely DashPilot. Close DashPilot, then tap Connect"
                      else "The DashKit didn't finish connecting (no answer to $stage). Tap Connect to try again")
                close()
            }
        }, CONNECTING, android.os.SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS)
    }

    /** Finds the services, once per connect: after the MTU answer, or without it when it doesn't come. */
    private fun discover(g: BluetoothGatt, why: String) {
        if (stage != "the MTU request" || gatt !== g) return
        stage = "service discovery"
        log("discovering services ($why)")
        if (!g.discoverServices()) state("Service discovery couldn't start")
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, state: Int, newState: Int) {
            log("connection state $newState (status $state)")
            // a bigger MTU first: the status read (transmit counts, bus errors, Wi-Fi) is longer than the default 20 bytes.
            // No cache refresh here: the link is shared with DashPilot and the car's apps, and a refresh then can leave
            // the MTU or discovery unanswered. A stale cache is refreshed in onServicesDiscovered, once, if needed.
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                stage = "the MTU request"
                if (!g.requestMtu(185)) discover(g, "the MTU request couldn't start")
                // another client on this link may have set the MTU already: some stacks then never answer
                else main.postAtTime({ discover(g, "no MTU answer in ${MTU_WAIT_MS / 1000} s") }, CONNECTING, android.os.SystemClock.uptimeMillis() + MTU_WAIT_MS)
            }
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                lost()
                // a GATT client left open keeps one of Android's few slots, and reconnects on its own
                runCatching { g.close() }
                if (gatt === g) { gatt = null; transmit = null; control = null; main.removeCallbacksAndMessages(CONNECTING) }
                state(if (state == BluetoothGatt.GATT_SUCCESS) "The DashKit's Bluetooth link ended" else "The DashKit's Bluetooth link ended (status $state)")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, state: Int) {
            log("MTU $mtu (status $state)")
            discover(g, "MTU answered")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, state: Int) {
            transmit = g.getService(TX_SERVICE)?.getCharacteristic(TX_LINES)
            control = g.getService(CAN_SERVICE)?.getCharacteristic(CONTROL)
            log("services discovered (status $state): transmit ${transmit != null}, control ${control != null}")
            // Android remembers a paired device's services: after a firmware update, have it look again, once
            if (transmit == null && !refreshed) { refreshed = true; log("refreshing the service cache"); runCatching { g.javaClass.getMethod("refresh").invoke(g) }; g.discoverServices(); return }
            if (transmit == null) {
                state(if (state != BluetoothGatt.GATT_SUCCESS) "Finding the DashKit's services failed (status $state)" else "This DashKit's firmware has no transmit service (it needs the canpilot-link build)")
                close(); return
            }
            connected = true
            main.removeCallbacksAndMessages(CONNECTING)
            // the DashKit from now on, whatever else is paired under its name
            preferences.edit { putString(ADDRESS, g.device.address) }
            state("Connected over Bluetooth")
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in API 33, and the only one called before it")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, state: Int) {
            if (Build.VERSION.SDK_INT < 33) read(characteristic.value, state)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, state: Int) {
            if (Build.VERSION.SDK_INT >= 33) read(value, state)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, state: Int) {
            if (state != BluetoothGatt.GATT_SUCCESS) lastRefusal = state
            done()
        }
    }

    private fun read(value: ByteArray?, state: Int) {
        val text = if (state == BluetoothGatt.GATT_SUCCESS) value?.toString(Charsets.US_ASCII) else null
        lastRead = text ?: "read failed ($state)"
        text?.lines()?.forEach { status.read(it) }
        done()
    }

    private fun lost() {
        connected = false; armed = false
        synchronized(waiting) { waiting.clear(); busy = false; step++ }
        main.removeCallbacksAndMessages(TIMEOUT)
    }

    private fun done() {
        synchronized(waiting) { busy = false; step++ }
        main.removeCallbacksAndMessages(TIMEOUT)
        next()
    }

    private fun next() {
        while (true) {
            var id = 0
            val run = synchronized(waiting) {
                if (busy) return
                waiting.removeFirstOrNull()?.also { busy = true; id = ++step } ?: return
            }
            if (run()) {
                // its callback calls done(); one that never comes (a link half gone) must not stop everything after it
                main.postAtTime({ timedOut(id) }, TIMEOUT, android.os.SystemClock.uptimeMillis() + STEP_TIMEOUT_MS)
                return
            }
            synchronized(waiting) { busy = false }
        }
    }

    /** Step [id] got no answer in [STEP_TIMEOUT_MS]: it is given up, and the next one goes. */
    private fun timedOut(id: Int) {
        val stuck = synchronized(waiting) { (busy && step == id).also { if (it) { busy = false; step++ } } }
        if (!stuck) return
        failedWrites++
        lastRead = "no answer from the DashKit within ${STEP_TIMEOUT_MS / 1000} s"
        next()
    }

    /** [first]: ahead of everything waiting, also when the queue is full (the keepalive must not be dropped): the newest waiting step goes then. */
    private fun queue(first: Boolean = false, step: () -> Boolean) {
        synchronized(waiting) {
            if (first) { waiting.addFirst(step); if (waiting.size > MAX_WAITING) waiting.removeLast() }
            else if (waiting.size >= MAX_WAITING) return
            else waiting.addLast(step)
        }
        next()
    }

    @Suppress("DEPRECATION")
    private fun write(characteristic: BluetoothGattCharacteristic?, bytes: ByteArray, withResponse: Boolean, first: Boolean = false) = queue(first) {
        val g = gatt
        if (g == null || characteristic == null) false
        else {
            characteristic.writeType = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            characteristic.value = bytes
            g.writeCharacteristic(characteristic).also { if (!it) failedWrites++ }
        }
    }

    /** Frames go without waiting for an answer each; arming and disarming are confirmed. */
    override fun send(line: String) {
        // only the line's end goes: a password may end in spaces
        if (!connected) return
        // as on USB: arming and disarming go ahead of anything still waiting (dropped), so a full queue can't drop them
        if (line == DashKitLine.ARM || line == DashKitLine.DISARM) synchronized(waiting) { waiting.clear() }
        write(transmit, line.removeSuffix("\n").toByteArray(Charsets.UTF_8), !line.startsWith("T,"))
    }

    /** Once a second while connected: keeps the firmware armed, reads its status, and now and then says the app is alive. */
    fun everySecond() {
        if (!connected) return
        // the status read (bus health, which sending depends on), and ahead of it the keepalive, go before the frames
        // still waiting, and without dropping them: a replay keeps every frame
        queue(first = true) { val g = gatt; val c = transmit; (g != null && c != null && g.readCharacteristic(c)).also { if (!it) lastRead = "the read couldn't start" } }
        if (armed) write(transmit, DashKitLine.ARM.removeSuffix("\n").toByteArray(Charsets.UTF_8), true, first = true)
        if (seconds++ % PING_EVERY == 0) write(control, byteArrayOf(PING, 0), true)
    }

    override fun close() = close(null)

    /** Closes the GATT client; [why], when given and a client was open, replaces what [onState] last said ("Connected"). */
    fun close(why: String?) {
        val open = gatt != null
        if (open) log("closing the GATT client" + (why?.let { ": $it" } ?: ""))
        main.removeCallbacksAndMessages(CONNECTING)
        lost()
        runCatching { gatt?.close() }
        gatt = null; transmit = null; control = null
        if (open && why != null) main.post { onState(why) }
    }

    private companion object {
        const val NAME = "DashKit"
        val CAN_SERVICE: UUID = UUID.fromString("CADA0000-CA00-B1E0-B0D6-C000AA0100A1")
        val CONTROL: UUID = UUID.fromString("CADA0004-CA00-B1E0-B0D6-C000AA0100A1")
        val TX_SERVICE: UUID = UUID.fromString("CADA0300-CA00-B1E0-B0D6-C000AA0100A1")
        val TX_LINES: UUID = UUID.fromString("CADA0301-CA00-B1E0-B0D6-C000AA0100A1")
        /** The firmware's keepalive opcode (VC_CMD_PING): it drops a link whose pings stopped. */
        const val PING: Byte = 0x45
        const val PING_EVERY = 15
        /** Lines waiting for the radio; more than this and the newest are dropped: Bluetooth carries a few dozen frames a second. */
        const val MAX_WAITING = 64
        /** How long one GATT step may go unanswered before it is given up. */
        const val STEP_TIMEOUT_MS = 2000L
        /** The token of the steps' timeouts on [main]. */
        val TIMEOUT = Any()
        /** How long connecting may take, all steps together, before it is given up. */
        const val CONNECT_TIMEOUT_MS = 15_000L
        /** How long to wait for the MTU answer before finding the services without it. */
        const val MTU_WAIT_MS = 3_000L
        /** The token of connecting's own timeouts on [main]. */
        val CONNECTING = Any()
        const val TAG = "CANLensBle"
        const val STEPS = 50
        /** Preference: the address of the DashKit connected to last. */
        const val ADDRESS = "dashKitBle"
    }
}
