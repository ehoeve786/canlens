package com.ehoeve.canlens

import java.util.concurrent.ConcurrentLinkedQueue
import com.ehoeve.canlens.core.DashKitStatus
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import androidx.core.content.ContextCompat
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.ehoeve.canlens.core.DashKitLine
import com.ehoeve.canlens.core.DeviceClock
import com.ehoeve.canlens.core.FrameSink
import com.ehoeve.canlens.core.RecordingUpload
import com.ehoeve.canlens.core.appendCandump
import com.ehoeve.canlens.core.appendMarker
import com.ehoeve.canlens.core.appendDeviceLine
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.nio.charset.Charset
import kotlin.concurrent.thread

/** The name a document shows; its URI's last part when the provider won't say (access lost, provider gone): the read that follows says why. */
fun Context.displayName(uri: Uri): String =
    runCatching { contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()
        ?: uri.lastPathSegment ?: "file"

/** The ending of the file [writeWhole] writes first; one left by a kill mid-write is not a file of the app's. */
const val PART_FILE = ".part"

/**
 * Writes [text] to this file whole or not at all: to a file beside it first, flushed to the disk, then renamed over
 * it. A kill or a flat battery mid-write leaves the old file as it was instead of a cut-off one.
 */
fun File.writeWhole(text: String, charset: Charset = Charsets.UTF_8) {
    val part = File(parentFile, name + PART_FILE)
    try {
        FileOutputStream(part).use { it.write(text.toByteArray(charset)); it.fd.sync() }
        if (!part.renameTo(this)) throw IOException("can't replace $name")
    } catch (e: IOException) {
        part.delete()
        throw e
    }
}

/** The file's content, decompressed if it is zstd (rlog.zst), bzip2 (rlog.bz2) or gzip. */
fun Context.openDecompressed(uri: Uri): InputStream {
    // file:// only when All files access let the API open a path under Download/CANLens as a File
    val stream = if (uri.scheme == "file") {
        val path = uri.path ?: throw IOException("Can't open ${displayName(uri)}")
        java.io.FileInputStream(path)
    } else contentResolver.openInputStream(uri) ?: throw IOException("Can't open ${displayName(uri)}")
    val raw = BufferedInputStream(stream, 1 shl 16)
    // the decompressors read a header at once: one that throws leaves [raw] for us to close
    return try {
        raw.mark(4)
        val magic = ByteArray(4)
        val n = raw.read(magic)
        raw.reset()
        fun at(i: Int) = if (i < n) magic[i].toInt() and 0xFF else -1
        when {
            at(0) == 0x28 && at(1) == 0xB5 && at(2) == 0x2F && at(3) == 0xFD -> ZstdInputStream(raw).setContinuous(true)
            at(0) == 'B'.code && at(1) == 'Z'.code && at(2) == 'h'.code -> BZip2CompressorInputStream(raw, true)
            at(0) == 0x1F && at(1) == 0x8B -> GZIPInputStream(raw)
            else -> raw
        }
    } catch (e: Exception) {
        raw.close()
        throw e
    }
}

/** The user would not let the app at a device: retrying would only ask again, so a live stream ends on it. */
class AccessRefused(message: String) : IOException(message)

/** Monotonic microseconds that start at the wall clock: a clock change mid-stream can't reorder frames. */
class Clock {
    private val wallMicros = System.currentTimeMillis() * 1000
    private val startNanos = SystemClock.elapsedRealtimeNanos()
    fun micros() = wallMicros + (SystemClock.elapsedRealtimeNanos() - startNanos) / 1000
}

/**
 * Writes a live stream to `Download/CANLens/<source>/<recording>/can-log-<source>-<time>.log.zst` (source: comma or dashkit)
 * in candump format, zstd-compressed, stamped with the phone's clock. [folder] (`<source>/<recording>`) holds all of a
 * recording's files; `<recording>` is named after its first file, [firstName]. What the devices say of themselves goes
 * to a plain-text file per device beside it, `comma-log-<time>.log` and `dashkit-log-<time>.log` ([note]), made at
 * that device's first line: each line as it came, after the phone's time.
 *
 * The stream only appends lines to a buffer in memory: a thread of the recorder's own makes the files, compresses and
 * writes, so neither the stream (which holds the store's lock while it calls [write]) nor the screen waits on storage.
 * [onFile] is told of each file once it exists, [onEnd] (with why, when a write failed: storage full) once the last one
 * is closed; both on that thread.
 */
class Recorder(
    private val context: Context,
    private val source: String,
    private val onFile: (folder: String, name: String, uri: Uri) -> Unit = { _, _, _ -> },
    private val onEnd: (problem: String?) -> Unit = {},
    /** A new file of the recording starts once the current one holds this many compressed bytes (Settings › Recordings; tests set less). */
    private val maxFileBytes: Long = RecordingUpload.splitBytes(Uploads.splitMiB(context)),
) : Closeable {
    private val clock = Clock()
    val firstName = fileName()
    val folder = "$source/" + firstName.removeSuffix(".log.zst")

    private val lock = Object()
    /** Lines not written yet, and the buffer the writer has (swapped each time it takes what is pending). */
    private var pending = StringBuilder(BUFFER_CHARS)
    private var spare = StringBuilder(BUFFER_CHARS)
    /** Where in [pending] the next file begins ([rollOver]); -1 when it doesn't. */
    private var rollAt = -1
    private var closed = false
    @Volatile private var failed = false
    /** Device log lines not written yet, by device ([note]). */
    private val notes = LinkedHashMap<String, StringBuilder>()
    /** The phone's time zone when the recording began: every line of its device logs carries that offset. */
    private val zone = java.time.ZoneId.systemDefault()
    /** Compressed bytes that have reached the current file. Touched only on the writer thread, so set up before it starts. */
    private var written: CountingStream? = null

    init { thread(name = "recorder") { writeAll() } }

    /** The time a frame written now would get. */
    fun now() = clock.micros()

    /** Adds a note at [timeMicros] (from [now]); it is read back as a marker when the log is opened. */
    fun marker(timeMicros: Long, note: String) = add { it.appendMarker(timeMicros, note) }

    /** What a device ("comma", "dashkit") said of itself (stats, log lines), at the time it came: into that device's log file. */
    fun note(source: String, text: String) {
        synchronized(lock) {
            if (closed || failed) return
            val idle = idle()
            notes.getOrPut(source) { StringBuilder() }.appendDeviceLine(clock.micros() / 1000, zone, text)
            if (idle) lock.notify()
        }
    }

    /** Nothing waits to be written. Under [lock]. */
    private fun idle() = pending.isEmpty() && notes.values.all { it.isEmpty() }

    /** A failed write (storage full) ends the recording; it never disturbs the stream. */
    fun write(bus: Int, id: Int, data: ByteArray, offset: Int, length: Int) = add { it.appendCandump(clock.micros(), bus, id, data, offset, length) }

    private inline fun add(line: (StringBuilder) -> Unit) {
        synchronized(lock) {
            if (closed || failed) return
            val idle = idle()
            line(pending)
            // the writer sleeps while there is nothing to write: the first line wakes it, a full buffer hurries it
            if (idle || pending.length >= BUFFER_CHARS) lock.notify()
        }
    }

    /** Goes on in a new file of the same recording, from the next line on. */
    fun rollOver() {
        synchronized(lock) { if (!closed && rollAt < 0) { rollAt = pending.length; lock.notify() } }
    }

    /** Ends the recording: what is pending is still written, then the file is closed. Doesn't wait for that. */
    override fun close() {
        synchronized(lock) { closed = true; lock.notify() }
    }

    private fun writeAll() {
        var writer: Writer? = null
        // each device's log file, made at its first line: a DashKit stream makes no comma log
        val logs = HashMap<String, Writer>()
        // files being written, which the upload leaves alone until they are closed
        var canName = firstName
        val logNames = ArrayList<String>()
        var problem: String? = null
        try {
            writer = open(firstName)
            while (true) {
                val text: StringBuilder
                val roll: Int
                val done: Boolean
                val said: List<Pair<String, String>>
                synchronized(lock) {
                    if (!closed && rollAt < 0 && idle()) lock.wait()
                    // then a moment more, so lines go to the file in batches
                    if (!closed && rollAt < 0 && pending.length < BUFFER_CHARS) lock.wait(FLUSH_MS)
                    text = pending
                    pending = spare.also { it.setLength(0) }
                    spare = text
                    roll = rollAt
                    rollAt = -1
                    done = closed
                    said = notes.filterValues { it.isNotEmpty() }.map { (device, lines) -> device to lines.toString().also { lines.setLength(0) } }
                }
                for ((device, lines) in said) {
                    val log = logs.getOrPut(device) { openLog(device).also { (name, _) -> logNames += name }.second }
                    log.write(lines)
                    // a few lines a second: on the storage at once, so a crash or a flat battery loses none of them
                    log.flush()
                }
                // a size split ends the file after whole batches, so every line lands in exactly one file
                val at = if (roll >= 0) roll else text.length
                writer!!.append(text, 0, at)
                if (roll >= 0 || (!done && (written?.count ?: 0L) >= maxFileBytes)) {
                    writer.close()
                    writer = null
                    Uploads.closed(context, canName)
                    canName = fileName()
                    writer = open(canName)
                    writer.append(text, at, text.length)
                }
                if (done) break
            }
        } catch (e: Exception) {
            failed = true
            problem = e.message ?: e.javaClass.simpleName
        } finally {
            runCatching { writer?.close() }
            for (log in logs.values) runCatching { log.close() }
            for (name in logNames + canName) Uploads.closed(context, name)
        }
        onEnd(problem)
    }

    private fun fileName() = "can-log-$source-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(Date()) + ".log.zst"

    /** Makes [name] in the recording's folder in Downloads. Pending until [publish], so an upload won't take a half-written file. */
    private fun create(name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            // octet-stream: Android keeps the .zst and .log names instead of adding .txt
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CANLens/" + folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Can't create $name in Downloads")
    }

    /** The file is complete: the uploader may take it. */
    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        context.contentResolver.update(uri, values, null, null)
    }

    /** Clears pending when the stream is closed, including a close from the writer's own thread. */
    private inner class StoredWriter(private val uri: Uri, private val out: Writer) : Writer() {
        private var closed = false
        override fun write(cbuf: CharArray, off: Int, len: Int) = out.write(cbuf, off, len)
        override fun flush() = out.flush()
        override fun close() {
            if (closed) return
            closed = true
            out.close()
            publish(uri)
        }
    }

    /** [device]'s own log file of this recording, plain text: `<device>-log-<time>.log`, the time of the recording's first file. */
    private fun openLog(device: String): Pair<String, Writer> {
        val name = "$device-log-" + firstName.removePrefix("can-log-$source-").removeSuffix(".log.zst") + ".log"
        Uploads.opened(name)
        // not yet in the recorder's list of open files, so a failure here takes the name off the busy set itself
        val uri = try { create(name) } catch (e: Exception) { Uploads.closed(context, name); throw e }
        return try {
            name to StoredWriter(uri, (context.contentResolver.openOutputStream(uri) ?: throw IOException("Can't write $name")).bufferedWriter(Charsets.UTF_8))
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            Uploads.closed(context, name)
            throw e
        }
    }

    /** Makes [name] in the recording's folder in Downloads, for the CAN log. */
    private fun open(name: String): Writer {
        Uploads.opened(name)
        val uri = create(name)
        // zstd as it is written: about a tenth of the size, and the reader takes it as it is, a cut-off end included
        val writer = try {
            val counted = CountingStream(context.contentResolver.openOutputStream(uri) ?: throw IOException("Can't write $name"))
            written = counted
            StoredWriter(uri, ZstdOutputStream(counted).bufferedWriter(Charsets.US_ASCII))
        } catch (e: Exception) {
            // no empty file left behind in Downloads
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw e
        }
        onFile(folder, name, uri)
        return writer
    }

    private class CountingStream(out: java.io.OutputStream) : java.io.FilterOutputStream(out) {
        var count = 0L; private set
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }

    private companion object {
        /** About a quarter second of a busy stream: the writer takes it then, or every [FLUSH_MS]. */
        const val BUFFER_CHARS = 64 * 1024
        const val FLUSH_MS = 200L
    }
}

/**
 * The DashKit's USB-C port: the ESP32-S3's built-in USB serial (CDC), read with Android's USB host API.
 * No control-line requests are sent: on this chip DTR/RTS are the reset and boot-mode lines.
 */
class DashKitUsb(private val context: Context) : TxLink, Closeable {
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    @Volatile private var closed = false

    /** What the DashKit last reported about transmitting and its CAN controllers. */
    override val status = DashKitStatus()
    @Volatile override var armed = false
    @Volatile override var failedWrites = 0L; private set
    private val outbox = ConcurrentLinkedQueue<ByteArray>()

    /**
     * Queues a line for the DashKit ([DashKitLine.transmit]); it goes out within a few milliseconds. Arming and
     * disarming go ahead of anything still waiting (dropped), and at most [MAX_WAITING] lines wait.
     */
    override fun send(line: String) {
        if (line == DashKitLine.ARM || line == DashKitLine.DISARM) outbox.clear() else if (outbox.size >= MAX_WAITING) return
        outbox += line.toByteArray(Charsets.US_ASCII)
    }

    fun find(): UsbDevice? = manager.deviceList.values.firstOrNull { it.vendorId == ESPRESSIF && it.productId == USB_SERIAL_JTAG }

    /** Asks the user for access to [device] if needed; blocks until answered. */
    private fun permitted(device: UsbDevice): Boolean {
        if (manager.hasPermission(device)) return true
        val answered = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) = answered.countDown()
        }
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = PendingIntent.getBroadcast(context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags)
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            manager.requestPermission(device, intent)
            answered.await(60, TimeUnit.SECONDS)
        } finally {
            context.unregisterReceiver(receiver)
        }
        return manager.hasPermission(device)
    }

    /**
     * Restarts the DashKit by the chip's own reset line, whatever its firmware is doing: the ESP32-S3's USB serial
     * holds the chip in reset while RTS is set, and with DTR clear it starts the firmware, not the bootloader.
     * Blocks while USB access is asked for. Null when done, else why not.
     */
    fun restart(): String? {
        val device = find() ?: return "No DashKit on USB"
        if (!permitted(device)) return "USB access to the DashKit was not allowed"
        val control = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
            ?: return "The DashKit's USB port has no serial control interface"
        val connection = manager.openDevice(device) ?: return "Can't open the DashKit's USB port"
        try {
            connection.claimInterface(control, true)
            // CDC SET_CONTROL_LINE_STATE: RTS on (reset), then both off (run); the second may find it already gone
            if (connection.controlTransfer(0x21, 0x22, RTS, control.id, null, 0, 200) < 0) return "The DashKit didn't take the reset"
            Thread.sleep(100)
            connection.controlTransfer(0x21, 0x22, 0, control.id, null, 0, 200)
        } finally {
            connection.close()
        }
        return null
    }

    /**
     * Installs [image] through the USB port (the firmware's "O,<size>" command: written to its other OTA slot, then it
     * restarts). [progress] gets the percentage sent. Blocks; the firmware's answer, "O,ok" or "O,error <why>".
     */
    fun flash(image: ByteArray, progress: (Int) -> Unit): String {
        val device = find() ?: throw IOException("No DashKit on USB")
        if (!permitted(device)) throw AccessRefused("USB access to the DashKit was not allowed")
        val data = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            ?: throw IOException("The USB device has no serial interface")
        val endpoints = (0 until data.endpointCount).map { data.getEndpoint(it) }.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
        val input = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: throw IOException("No way to read from the DashKit")
        val output = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: throw IOException("No way to write to the DashKit")
        val connection = manager.openDevice(device) ?: throw IOException("Can't open the DashKit's USB port")
        try {
            if (!connection.claimInterface(data, true)) throw IOException("Can't claim the DashKit's serial interface")
            fun write(bytes: ByteArray, from: Int, count: Int) {
                var at = from
                while (at < from + count) {
                    val sent = connection.bulkTransfer(output, bytes, at, minOf(16384, from + count - at), 5000)
                    if (sent <= 0) throw IOException("The DashKit stopped taking the image")
                    at += sent
                }
            }
            val head = "O,${image.size}\n".toByteArray()
            write(head, 0, head.size)
            // its 1 KB USB buffer loses what comes faster than flash writes: send USB_CHUNK bytes per "K" line it sends,
            // then wait for the "O" line among its frame lines (the check after the last chunk takes a while)
            var sent = 0
            var told = 0
            val chunk = ByteArray(16384)
            val line = StringBuilder()
            var until = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < until) {
                val n = connection.bulkTransfer(input, chunk, chunk.size, 500)
                for (i in 0 until maxOf(n, 0)) {
                    val c = chunk[i].toInt().toChar()
                    if (c != '\n') { if (line.length < 200) line.append(c); continue }
                    val text = line.trimEnd('\r').toString()
                    line.setLength(0)
                    if (text.startsWith("O,")) return if (sent == 0 && "stopped" in text) "$text (this firmware can't install over USB yet: install a newer one with DashPilot once)" else text
                    if (text != "K" || sent >= image.size) continue
                    val count = minOf(USB_CHUNK, image.size - sent)
                    write(image, sent, count)
                    sent += count
                    until = SystemClock.elapsedRealtime() + if (sent < image.size) 30_000 else 60_000
                    val percent = sent * 100L / image.size
                    if (percent >= told + 10) { told = percent.toInt(); progress(told) }
                }
            }
            throw IOException(if (sent == 0) "no answer: this DashKit's firmware can't install over USB yet: install a newer one with DashPilot once" else "the DashKit stopped answering")
        } finally {
            connection.close()
        }
    }

    /** Reads frames into [sink] until [close], the sink returns false, or the cable is pulled (IOException); [ready] once the port is ours. */
    fun run(sink: FrameSink, ready: () -> Unit = {}) {
        val device = find() ?: throw IOException("No DashKit on USB")
        if (!permitted(device)) throw AccessRefused("USB access to the DashKit was not allowed")
        var input: UsbEndpoint? = null
        var output: UsbEndpoint? = null
        val data = (0 until device.interfaceCount).map { device.getInterface(it) }.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
            ?: throw IOException("The USB device has no serial interface")
        for (i in 0 until data.endpointCount) {
            val e = data.getEndpoint(i)
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) input = e else output = e
        }
        val connection = manager.openDevice(device) ?: throw IOException("Can't open the DashKit's USB port")
        try {
            if (input == null || !connection.claimInterface(data, true)) throw IOException("Can't claim the DashKit's serial interface")
            ready()
            val clock = Clock()
            val busClock = DeviceClock()
            val chunk = ByteArray(16384)
            val line = StringBuilder(64)
            val payload = ByteArray(64)
            val request = DashKitLine.STREAM_ALL.toByteArray()
            val arm = DashKitLine.ARM.toByteArray()
            var lastRequest = 0L
            var silentSince = SystemClock.elapsedRealtime()
            var listedAt = 0L
            while (!closed) {
                val now = SystemClock.elapsedRealtime()
                if (output != null && now - lastRequest >= 1000) {
                    connection.bulkTransfer(output, request, request.size, 100)
                    // a keepalive that didn't go out is a line not delivered: the firmware disarms itself two seconds on
                    if (armed && connection.bulkTransfer(output, arm, arm.size, 100) < arm.size) failedWrites++
                    lastRequest = now
                }
                while (output != null) {
                    val next = outbox.poll() ?: break
                    // a transmit line the port didn't take is dropped: counted, so the sheet can say so
                    if (connection.bulkTransfer(output, next, next.size, 100) < next.size) failedWrites++
                }
                // a short wait, so that a line to send never sits long behind a silent bus
                val n = connection.bulkTransfer(input, chunk, chunk.size, 20)
                if (n <= 0) {
                    // a timeout and a pulled cable both give -1: tell them apart by whether the device is still listed
                    // asked once a second, not at every 20 ms timeout: listing the devices is a call to the system
                    if (now - silentSince > 1000 && now - listedAt >= 1000) { listedAt = now; if (find() == null) throw IOException("DashKit unplugged") }
                    continue
                }
                silentSince = now
                val time = clock.micros()
                for (i in 0 until n) {
                    val c = chunk[i].toInt().toChar()
                    if (c == '\n') {
                        if (line.startsWith("A,") || line.startsWith("E,")) { if (!DashKitLine.parse(line.toString(), time, payload, sink, busClock)) return } else status.read(line.toString())
                        line.setLength(0)
                    } else if (c != '\r' && line.length < 200) line.append(c)
                }
            }
        } finally {
            connection.releaseInterface(data)
            connection.close()
        }
    }

    override fun close() { closed = true }

    companion object {
        /** Why a DashKit stream can't start with no screen to ask for USB access, or null when it can. */
        fun notReady(context: Context): String? {
            val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val device = manager.deviceList.values.firstOrNull { it.vendorId == ESPRESSIF && it.productId == USB_SERIAL_JTAG }
                ?: return "no DashKit on this phone's USB-C port"
            return if (manager.hasPermission(device)) null else "no USB access to the DashKit yet: open CANLens once with it plugged in"
        }

        const val ESPRESSIF = 0x303A
        const val USB_SERIAL_JTAG = 0x1001
        /** The RTS bit of CDC's control line state: the ESP32-S3's reset line. */
        private const val RTS = 2
        /** Install image bytes per "K" from the DashKit: half its USB buffer (firmware can_manager.c USB_CHUNK). */
        private const val USB_CHUNK = 512
        /** Transmit lines waiting for the USB port; more are dropped (the sender is told by the firmware's counts). */
        const val MAX_WAITING = 64
        private const val ACTION_PERMISSION = "com.ehoeve.canlens.USB_PERMISSION"
    }
}
