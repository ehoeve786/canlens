package com.ehoeve.canlens

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import com.ehoeve.canlens.core.DashKitLine
import com.ehoeve.canlens.core.DashKitStatus
import java.io.Closeable
import java.util.UUID

/** A way to ask a DashKit to transmit: its USB port or Bluetooth. */
interface TxLink {
    val status: DashKitStatus
    /** While true the firmware is kept armed; it disarms itself two seconds after this stops. */
    var armed: Boolean
    /** Queues a line of [DashKitLine]. */
    fun send(line: String)
}

/**
 * The DashKit's transmit service over Bluetooth LE, for when its USB port belongs to the comma 3X. The phone is
 * already bonded with the DashKit through DashPilot; this opens its own GATT client on that bond, writes transmit
 * lines and reads the status back. It subscribes to nothing and writes no filter, so DashPilot's stream is untouched.
 * Needs BLUETOOTH_CONNECT on Android 12 and later; the caller asks for it.
 */
@SuppressLint("MissingPermission")
class DashKitBle(private val context: Context, private val onState: (String) -> Unit) : TxLink, Closeable {
    override val status = DashKitStatus()
    @Volatile override var armed = false
    @Volatile var connected = false; private set
    /** The last status read as it came, and the last write the DashKit refused (GATT status), for troubleshooting. */
    @Volatile var lastRead: String? = null; private set
    @Volatile var lastRefusal = 0; private set

    private var gatt: BluetoothGatt? = null
    private var transmit: BluetoothGattCharacteristic? = null
    private var control: BluetoothGattCharacteristic? = null
    /** GATT does one thing at a time: what waits its turn, and whether something is under way. */
    private val waiting = ArrayDeque<() -> Boolean>()
    private var busy = false
    private var seconds = 0
    private var refreshed = false

    /** Starts connecting to the bonded DashKit; the result arrives through [onState]. */
    fun open() {
        close()
        refreshed = false
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val device = runCatching { adapter?.bondedDevices?.firstOrNull { it.name == NAME } }.getOrNull()
        if (adapter == null || !adapter.isEnabled || device == null) {
            onState(if (adapter?.isEnabled != true) "Bluetooth is off" else "No paired DashKit. Pair it in DashPilot first.")
            return
        }
        onState("Connecting to the DashKit")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, state: Int, newState: Int) {
            // a bigger MTU first: the status read (transmit counts, bus errors, Wi-Fi) is longer than the default 20 bytes
            // Android keeps a paired device's services from before a firmware update: forget them on every connect
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                runCatching { g.javaClass.getMethod("refresh").invoke(g) }
                if (!g.requestMtu(185)) g.discoverServices()
            }
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                lost()
                // a GATT client left open keeps one of Android's few slots, and reconnects on its own
                runCatching { g.close() }
                if (gatt === g) { gatt = null; transmit = null; control = null }
                onState("The DashKit's Bluetooth link ended")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, state: Int) { g.discoverServices() }

        override fun onServicesDiscovered(g: BluetoothGatt, state: Int) {
            transmit = g.getService(TX_SERVICE)?.getCharacteristic(TX_LINES)
            control = g.getService(CAN_SERVICE)?.getCharacteristic(CONTROL)
            // Android remembers a paired device's services: after a firmware update, have it look again, once
            if (transmit == null && !refreshed) { refreshed = true; runCatching { g.javaClass.getMethod("refresh").invoke(g) }; g.discoverServices(); return }
            if (transmit == null) { onState("This DashKit's firmware has no transmit service (it needs the canpilot-link build)"); close(); return }
            connected = true
            onState("Connected over Bluetooth")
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
        synchronized(waiting) { waiting.clear(); busy = false }
    }

    private fun done() {
        synchronized(waiting) { busy = false }
        next()
    }

    private fun next() {
        while (true) {
            val step = synchronized(waiting) { if (busy) null else waiting.removeFirstOrNull()?.also { busy = true } } ?: return
            if (step()) return   // its callback calls done()
            synchronized(waiting) { busy = false }
        }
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
            g.writeCharacteristic(characteristic)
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

    override fun close() {
        lost()
        runCatching { gatt?.close() }
        gatt = null; transmit = null; control = null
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
    }
}
