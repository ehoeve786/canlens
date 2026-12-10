package com.ehoeve.canlens.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Receives CAN frames. `data[offset until offset + length]` is only valid during the call.
 * Returns false to make the producer stop.
 */
fun interface FrameSink {
    fun frame(timeMicros: Long, bus: Int, id: Int, data: ByteArray, offset: Int, length: Int): Boolean
}

/**
 * Frame ids as the app keeps them: a standard id as it is, an extended id as it is when above 0x7FF and with
 * [EXTENDED] added when not, so a short extended id never shares a message with the standard one. Anything above
 * 0x7FF is extended: rlogs say no more than that.
 */
object CanId {
    const val EXTENDED = 1 shl 29
    fun of(id: Long, extended: Boolean): Int = (id and 0x1FFFFFFF).toInt().let { if (extended && it <= 0x7FF) it or EXTENDED else it }
    fun isExtended(id: Int) = id > 0x7FF
    /** The id on the wire, without [EXTENDED]. */
    fun raw(id: Int) = id and 0x1FFFFFFF
}

/**
 * All frames of the open logs or the live stream, in arrival order, in fixed-size chunks of primitive arrays
 * (about 19 bytes a frame, no object per frame, all of it in buffers from [allocate], which the app takes from outside
 * its heap: the phone's memory is the limit, not the heap). One writer thread, any number of readers: a reader takes
 * [chunks] and each chunk's [Chunk.size] once and may read everything below them without locking.
 * Readers rely on the frames being in time order: a log is read as written, and a live store keeps it so (see [frame]).
 */
class FrameStore(val maxChunks: Int = 40) : FrameSink {

    /** Arrays kept in a buffer from [allocate], read and written like arrays. Absolute access: readers on other threads are safe. */
    class Ints(n: Int) {
        private val b = allocate(n * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
        operator fun get(i: Int): Int = b.get(i)
        operator fun set(i: Int, v: Int) { b.put(i, v) }
    }
    class Shorts(n: Int) {
        private val b = allocate(n * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        operator fun get(i: Int): Short = b.get(i)
        operator fun set(i: Int, v: Short) { b.put(i, v) }
    }
    class Bytes(@JvmField val size: Int) {
        private val b = allocate(size)
        operator fun get(i: Int): Byte = b.get(i)
        operator fun set(i: Int, v: Byte) { b.put(i, v) }
        // byte by byte at absolute places: a bulk get goes through the buffer's position, which readers on other threads share
        fun get(from: Int, into: ByteArray, at: Int, length: Int) { for (k in 0 until length) into[at + k] = b.get(from + k) }
        /** The one writer's own view (a position of its own), for bulk puts; only [put] moves it, under the store's lock. */
        private val writer = b.duplicate()
        fun put(at: Int, from: ByteArray, offset: Int, length: Int) { (writer as java.nio.Buffer).position(at); writer.put(from, offset, length) }

        /** For a scan that copies every frame, on one thread: bulk gets through a position of its own, twice as fast on a phone. */
        fun reader() = Reader(b.duplicate())
        class Reader(private val b: ByteBuffer) {
            // as a Buffer: ByteBuffer's own position(Int) is missing on older Androids
            fun get(from: Int, into: ByteArray, at: Int, length: Int) { (b as java.nio.Buffer).position(from); b.get(into, at, length) }
        }
    }

    class Chunk {
        /** Time since [originMicros] in units of 100 µs. */
        @JvmField val time = Ints(CAPACITY)
        /** Index into [messages], as an unsigned short. */
        @JvmField val message = Shorts(CAPACITY)
        /** End of each frame's payload in [blob]; it starts where the previous one ends. */
        @JvmField val end = Ints(CAPACITY)
        @JvmField val blob = Bytes(CAPACITY * 8)
        /** Bit b: byte b differs from the message's previous frame; bit 7 stands for byte 7 and all after it. 0 for a message's first frame. */
        @JvmField val changed = Bytes(CAPACITY)
        @Volatile @JvmField var size = 0

        fun start(index: Int) = if (index == 0) 0 else end[index - 1]

        /** A copy of the payload of frame [index]. */
        fun payload(index: Int): ByteArray = start(index).let { from -> ByteArray(end[index] - from).also { blob.get(from, it, 0, it.size) } }
    }

    class Message(val bus: Int, val id: Int, val index: Int, @JvmField val firstTime: Int) {
        @Volatile @JvmField var count = 0L
        @Volatile @JvmField var lastTime = firstTime
        /** Payload of the latest frame; replaced, never modified. */
        @Volatile @JvmField var data = ByteArray(0)
        /** Which bytes of [data] differ from the frame before it, as in [Chunk.changed]. */
        @Volatile @JvmField var changed = 0

        /** Average frames per second over the time this message was seen. */
        val rate: Double get() = if (lastTime > firstTime) (count - 1) * TICKS_PER_SECOND / (lastTime - firstTime) else 0.0

        /** A frame a device sent rather than heard (the comma's echo, a DashKit `E` line): bus [SENT_BUS] + the car bus. */
        val sent: Boolean get() = bus >= SENT_BUS

        /** The car bus the frame was on: [bus] itself, or the one a sent frame went out on. */
        val carBus: Int get() = if (bus in SENT_BUS until 2 * SENT_BUS) bus - SENT_BUS else bus

        /** Which recording the frame came from: 0 for the open data, 1 for the first merged log ([MERGED_BUS]), and so on. */
        val recording: Int get() = (bus and 63) / MERGED_BUS
    }

    /** [chunks] and [messages] published as one, so a reader never pairs the chunks of a merge with the messages from before it. */
    private class Held(@JvmField val chunks: Array<Chunk>, @JvmField val messages: Array<Message>)

    @Volatile private var held = Held(emptyArray(), emptyArray())
    val chunks: Array<Chunk> get() = held.chunks
    val messages: Array<Message> get() = held.messages
    /** Timestamp of time 0, in the source's own clock. */
    @Volatile var originMicros = Long.MIN_VALUE; private set
    @Volatile var lastTime = 0; private set
    @Volatile var frameCount = 0L; private set
    /**
     * The wall clock (µs since 1970) minus the source's clock, as a live stream measures it when frames arrive: the
     * least seen, which is the one least delayed on the way. Long.MAX_VALUE when not measured.
     */
    @Volatile var wallOffsetMicros = Long.MAX_VALUE
    /** Set when a log did not fit: the frames after the limit were not loaded. */
    @Volatile var truncated = false; private set
    /** Live streams drop their oldest chunk when full; logs stop loading instead. */
    @Volatile var dropOldest = false

    /** Chunks a store may take that is to be [merge]d into this one, so that the merged frames still fit in [maxChunks]: `FrameStore(store.spareChunks)`. */
    val spareChunks: Int get() = (maxChunks - chunks.size).coerceAtLeast(1)

    private val byKey = HashMap<Long, Message>()
    /** Per bus below 128, the start and end ticks (in pairs) of each stretch over [GAP_TICKS] with no frame: the stream cut off, or the bus asleep. */
    @Volatile private var gaps = emptyMap<Int, IntArray>()
    private val busLast = IntArray(128) { Int.MIN_VALUE }

    /**
     * A live store's frames keep their arrival order: two sources write it (the comma's `can` events, one time stamp
     * per batch of about 10 ms, and dashkitd's candump lines), so a frame can be stamped a little before the one
     * already held. Such a frame gets the latest time held instead, so it goes back in time by no more than that
     * reorder, and every reader's in-order scans and binary searches stay right without a window of their own.
     * A time more than 59 hours from the first frame's ends the store as [truncated].
     */
    @Synchronized
    override fun frame(timeMicros: Long, bus: Int, id: Int, data: ByteArray, offset: Int, length: Int): Boolean {
        if (truncated || length < 0 || length > MAX_PAYLOAD) return !truncated
        if (originMicros == Long.MIN_VALUE) originMicros = timeMicros
        var ticks = (timeMicros - originMicros) / MICROS_PER_TICK
        if (ticks !in Int.MIN_VALUE..Int.MAX_VALUE) { truncated = true; return false }
        if (dropOldest && frameCount > 0 && ticks < lastTime) ticks = lastTime.toLong()
        val time = ticks.toInt()
        if (bus in 0..127) {
            val before = busLast[bus]
            busLast[bus] = time
            if (before != Int.MIN_VALUE && time - before > GAP_TICKS) gaps = gaps + (bus to (gaps[bus] ?: IntArray(0)) + intArrayOf(before, time))
        }
        val key = bus.toLong() shl 32 or (id.toLong() and 0xFFFFFFFFL)
        val seen = byKey[key]
        if (seen == null && held.messages.size >= 65536) return true
        var chunk = held.chunks.lastOrNull()
        if (chunk == null || chunk.size == CAPACITY || chunk.start(chunk.size) + length > chunk.blob.size) {
            var kept = held.chunks
            if (kept.size >= maxChunks) {
                // before a new message is made for this frame: a log cut off here leaves no message without frames
                if (!dropOldest) { truncated = true; return false }
                kept = kept.copyOfRange(1, kept.size)
                // gaps before the oldest frame still held go with it: a live stream's list stays as long as what it holds
                dropGapsBefore(kept.firstOrNull()?.time?.get(0) ?: time)
            }
            chunk = Chunk()
            held = Held(kept + chunk, held.messages)
        }
        val message = seen ?: Message(bus, id, held.messages.size, time).also { byKey[key] = it; held = Held(held.chunks, held.messages + it) }
        val index = chunk.size
        val start = chunk.start(index)
        chunk.blob.put(start, data, offset, length)
        chunk.time[index] = time
        chunk.message[index] = message.index.toShort()
        chunk.end[index] = start + length
        val previous = message.data
        var changed = 0
        if (message.count > 0) {
            for (b in 0 until maxOf(length, previous.size)) {
                val current = if (b < length) data[offset + b].toInt() and 0xFF else 0
                val before = if (b < previous.size) previous[b].toInt() and 0xFF else 0
                if (current != before) changed = changed or (1 shl minOf(b, 7))
            }
        }
        chunk.changed[index] = changed.toByte()
        chunk.size = index + 1
        // a new copy only when the payload differs: most frames repeat the one before, and readers keep the old array
        if (changed != 0 || message.count == 0L || length != previous.size) message.data = data.copyOfRange(offset, offset + length)
        message.changed = changed
        message.lastTime = time
        message.count++
        lastTime = time
        frameCount++
        return true
    }

    /**
     * Puts the frames of [other] on this store's timeline, in time order with its own: [shiftMicros] is added to their
     * time stamps and [busOffset] to their bus numbers, which keeps the two recordings apart. Time 0 moves when
     * [other] starts earlier; the return value is how many ticks to add to times taken before the merge.
     * Both stores and the merged frames are held at once until it returns, so size [other] with [spareChunks];
     * frames past [maxChunks] are left out and the store is marked [truncated].
     */
    @Synchronized
    fun merge(other: FrameStore, shiftMicros: Long, bus: (Int) -> Int): Int {
        val merged = FrameStore(maxChunks)
        val oldOrigin = originMicros
        val mine = Cursor(this, 0)
        val theirs = Cursor(other, shiftMicros, bus)
        while (mine.micros != Long.MAX_VALUE || theirs.micros != Long.MAX_VALUE) {
            val next = if (mine.micros <= theirs.micros) mine else theirs
            if (!next.moveInto(merged)) break
        }
        held = merged.held; totals = null
        byKey.clear(); byKey.putAll(merged.byKey)
        gaps = merged.gaps; merged.busLast.copyInto(busLast)
        originMicros = merged.originMicros; lastTime = merged.lastTime; frameCount = merged.frameCount; truncated = truncated || merged.truncated
        return if (oldOrigin == Long.MIN_VALUE || originMicros == Long.MIN_VALUE) 0 else ((oldOrigin - originMicros) / MICROS_PER_TICK).toInt()
    }

    /**
     * Walks a store's frames in order; [micros] is the current frame's shifted time, Long.MAX_VALUE after the last. [bus]
     * gives each frame its bus in the merged data; a negative one leaves the frame out.
     */
    private class Cursor(private val store: FrameStore, private val shiftMicros: Long, private val bus: (Int) -> Int = { it }) {
        private val held = store.held
        private val chunks = held.chunks
        private val known = held.messages
        private var chunk = 0
        private var index = 0
        private val payload = ByteArray(MAX_PAYLOAD)
        private var reading: Chunk? = null
        private var blob: Bytes.Reader? = null
        var micros = Long.MAX_VALUE; private set

        init { settle() }

        private fun settle() {
            while (chunk < chunks.size && index >= chunks[chunk].size) { chunk++; index = 0 }
            micros = if (chunk < chunks.size) store.originMicros + chunks[chunk].time[index] * MICROS_PER_TICK + shiftMicros else Long.MAX_VALUE
        }

        /** Hands the current frame to [sink] and steps to the next; false when the sink is full. */
        fun moveInto(sink: FrameStore): Boolean {
            val from = chunks[chunk]
            val message = known[from.message[index].toInt() and 0xFFFF]
            val start = from.start(index)
            val to = bus(message.bus)
            val length = from.end[index] - start
            if (reading !== from) { reading = from; blob = from.blob.reader() }
            if (to >= 0) blob!!.get(start, payload, 0, length)
            val taken = to < 0 || sink.frame(micros, to, message.id, payload, 0, length)
            index++
            settle()
            return taken
        }
    }

    /** Gaps of [bus], start and end ticks in pairs. */
    internal fun gaps(bus: Int): IntArray = gaps[bus] ?: IntArray(0)

    /** Drops the gaps that ended before [first]. Pairs are in time order. */
    private fun dropGapsBefore(first: Int) {
        if (gaps.isEmpty()) return
        gaps = gaps.mapValues { (_, all) ->
            var g = 0
            while (g < all.size && all[g + 1] < first) g += 2
            if (g == 0) all else all.copyOfRange(g, all.size)
        }.filterValues { it.isNotEmpty() }
    }

    /** First time still held (later than 0 once a live stream has dropped chunks). */
    val firstTime: Int get() = chunks.firstOrNull()?.takeIf { it.size > 0 }?.time?.get(0) ?: 0

    /**
     * Goes up with every [clear]: whoever cleared the store last owns it. A log loading next to a live stream writes through
     * [ifOwner], so once the stream's start has cleared the store, nothing of the load lands in it.
     */
    @Volatile var owner = 0; private set

    /** Runs [write] under the store's lock if nothing cleared the store since [owner] was read; null otherwise. */
    fun <T> ifOwner(owner: Int, write: () -> T): T? = synchronized(this) { if (owner == this.owner) write() else null }

    @Synchronized
    fun clear() {
        owner++
        held = Held(emptyArray(), emptyArray()); totals = null; byKey.clear(); gaps = emptyMap(); busLast.fill(Int.MIN_VALUE)
        originMicros = Long.MIN_VALUE; lastTime = 0; frameCount = 0; truncated = false; wallOffsetMicros = Long.MAX_VALUE
    }

    /**
     * The time of day of [time], in µs since 1970: through [wallOffsetMicros] for a live stream, as it is for a log
     * stamped with a real clock (a recording, a candump log); null for one that isn't (an rlog: the comma's uptime).
     */
    fun wallMicros(time: Int): Long? {
        if (originMicros == Long.MIN_VALUE) return null
        val source = originMicros + time * MICROS_PER_TICK
        return when {
            wallOffsetMicros != Long.MAX_VALUE -> source + wallOffsetMicros
            originMicros > EPOCH_2001 -> source
            else -> null
        }
    }

    /**
     * Times (seconds) and values of [signal] in every held frame of [message] between [fromTime] and [toTime].
     * Frames too short for the signal, or carrying another multiplexed group, are left out.
     */
    fun series(message: Message, dbcMessage: DbcMessage, signal: Signal, fromTime: Int = Int.MIN_VALUE, toTime: Int = Int.MAX_VALUE, stop: () -> Boolean = { false }): Series =
        series(listOf(Triple(message, dbcMessage, signal)), fromTime, toTime, stop)[0]

    /**
     * [series] of several signals, each (message, its DBC message for the page selector, signal), in one pass over the
     * frames: a plot of eight signals reads the store once, not eight times. In the order of [requests].
     * [stop] is asked once per chunk: true (the result is no longer wanted) ends the pass early with what was read.
     */
    fun series(requests: List<Triple<Message, DbcMessage, Signal>>, fromTime: Int = Int.MIN_VALUE, toTime: Int = Int.MAX_VALUE, stop: () -> Boolean = { false }): List<Series> {
        val held = held
        val count = requests.size
        val times = Array(count) { FloatArray(1024) }
        val values = Array(count) { FloatArray(1024) }
        val n = IntArray(count)
        // by message index: the requests about it
        val asked = arrayOfNulls<IntArray>(held.messages.size)
        for ((r, request) in requests.withIndex()) {
            val m = request.first.index
            if (m < asked.size) asked[m] = (asked[m] ?: IntArray(0)) + r
        }
        val multiplexors = Array(count) { r -> requests[r].third.takeIf { it.muxValue >= 0 }?.let { requests[r].second.multiplexor } }
        val frame = ByteArray(MAX_PAYLOAD)
        if (count > 0) for (chunk in held.chunks) {
            if (stop()) break
            val size = chunk.size
            if (size == 0 || chunk.time[size - 1] < fromTime) continue
            if (chunk.time[0] > toTime) break
            val blob = chunk.blob.reader()
            // frames are in time order: the first one in the window is found by halving, not by reading up to it
            var first = 0
            if (chunk.time[0] < fromTime) { var high = size - 1; while (first < high) { val mid = (first + high) ushr 1; if (chunk.time[mid] >= fromTime) high = mid else first = mid + 1 } }
            for (i in first until size) {
                val m = chunk.message[i].toInt() and 0xFFFF
                val wanted = (if (m < asked.size) asked[m] else null) ?: continue
                val t = chunk.time[i]
                if (t < fromTime || t > toTime) continue
                val start = chunk.start(i)
                val length = chunk.end[i] - start
                var read = false
                for (r in wanted) {
                    val signal = requests[r].third
                    if (!signal.fits(length)) continue
                    if (!read) { blob.get(start, frame, 0, length); read = true }
                    val multiplexor = multiplexors[r]
                    if (multiplexor != null && (!multiplexor.fits(length) || multiplexor.raw(frame, 0) != signal.muxValue.toLong())) continue
                    var k = n[r]
                    if (k == times[r].size) { times[r] = times[r].copyOf(k * 2); values[r] = values[r].copyOf(k * 2) }
                    times[r][k] = t / TICKS_PER_SECOND.toFloat()
                    values[r][k] = signal.physical(signal.raw(frame, 0)).toFloat()
                    n[r] = ++k
                }
            }
        }
        return List(count) { r ->
            // the gaps of its bus (sent frames, on 128 up, have their bus's) that lie between its first and last sample
            val all = gaps[requests[r].first.carBus] ?: IntArray(0)
            val kept = ArrayList<Float>()
            val k = n[r]
            val ts = times[r]
            if (k > 1) for (g in all.indices step 2) if (all[g + 1] / TICKS_PER_SECOND.toFloat() > ts[0] && all[g] / TICKS_PER_SECOND.toFloat() < ts[k - 1]) { kept += all[g] / TICKS_PER_SECOND.toFloat(); kept += all[g + 1] / TICKS_PER_SECOND.toFloat() }
            Series(ts, values[r], k, kept.toFloatArray())
        }
    }

    /** Payload of the last frame of [message] at or before [time], or null. */
    fun frameAt(message: Message, time: Int): ByteArray? {
        val wanted = message.index.toShort()
        val all = chunks
        for (c in all.indices.reversed()) {
            val chunk = all[c]
            val size = chunk.size
            if (size == 0 || chunk.time[0] > time) continue
            // a chunk is in time order: start at its last frame at or before [time] instead of its end
            var last = 0
            var high = size - 1
            while (last < high) { val mid = (last + high + 1) ushr 1; if (chunk.time[mid] <= time) last = mid else high = mid - 1 }
            for (i in last downTo 0) if (chunk.message[i] == wanted) return chunk.payload(i)
        }
        return null
    }

    /** How often each payload bit of a message flipped inside a time window, and whether it ever flipped outside it. */
    class BitActivity(@JvmField val message: Message, bits: Int) {
        @JvmField val inside = IntArray(bits)
        @JvmField val outside = IntArray(bits)
        @JvmField var frames = 0
        /** Bits that changed in the window and at no other time: what to look at after pressing a button in the car. */
        val onlyInside: Int get() = inside.indices.count { inside[it] > 0 && outside[it] == 0 }
    }

    /**
     * Bit flips of every message, counted separately for frames in [fromTime]..[toTime] and for the rest, in one pass.
     * Index = byte * 8 + bit. Indexed like [messages]; null for a message that didn't occur.
     */
    fun bitActivity(fromTime: Int = Int.MIN_VALUE, toTime: Int = Int.MAX_VALUE, only: Message? = null): Array<BitActivity?> {
        val held = held
        if (only != null || dropOldest || (fromTime == Int.MIN_VALUE && toTime == Int.MAX_VALUE)) return scan(held, fromTime, toTime, only)
        // a log's whole-log flips once, then only the window: outside = whole log - inside
        val key = held to frameCount
        val all = totals?.takeIf { it.first == key }?.second ?: scan(held, Int.MIN_VALUE, Int.MAX_VALUE, null).also { totals = key to it }
        val known = held.messages
        val chunks = held.chunks
        val result = arrayOfNulls<BitActivity>(known.size)
        val previous = arrayOfNulls<ByteArray>(known.size)
        val previousLength = IntArray(known.size)
        // the window's first frame: chunks and the frames in them are in time order
        var c = chunks.indexOfFirst { it.size > 0 && it.time[it.size - 1] >= fromTime }
        if (c < 0) c = chunks.size
        var i = 0
        if (c < chunks.size) { var high = chunks[c].size - 1; while (i < high) { val mid = (i + high) ushr 1; if (chunks[c].time[mid] >= fromTime) high = mid else i = mid + 1 } }
        // each message's last frame before the window, back until every message seen before it has one
        var needed = known.count { it.firstTime < fromTime }
        var bc = c; var bi = i - 1
        while (needed > 0 && bc >= 0) {
            if (bi < 0) { if (--bc >= 0) bi = chunks[bc].size - 1; continue }
            val chunk = chunks[bc]
            val m = chunk.message[bi].toInt() and 0xFFFF
            if (m < known.size && previous[m] == null) {
                val start = chunk.start(bi)
                previous[m] = ByteArray(MAX_PAYLOAD).also { chunk.blob.get(start, it, 0, chunk.end[bi] - start) }
                previousLength[m] = chunk.end[bi] - start
                needed--
            }
            bi--
        }
        val frame = ByteArray(MAX_PAYLOAD)
        var blob = chunks.getOrNull(c)?.blob?.reader()
        while (c < chunks.size) {
            val chunk = chunks[c]
            if (i >= chunk.size) { c++; i = 0; blob = chunks.getOrNull(c)?.blob?.reader(); continue }
            if (chunk.time[i] > toTime) break
            val m = chunk.message[i].toInt() and 0xFFFF
            if (m < known.size) flips(chunk, blob!!, frame, i, m, known, result, previous, previousLength, true)
            i++
        }
        for (m in known.indices) {
            val whole = all.getOrNull(m) ?: continue
            val activity = result[m] ?: BitActivity(known[m], MAX_PAYLOAD * 8).also { result[m] = it }
            for (k in activity.outside.indices) activity.outside[k] = (whole.inside[k] - activity.inside[k]).coerceAtLeast(0)
        }
        return result
    }

    /** A log's whole-log [bitActivity], with the frames it was counted on. */
    @Volatile private var totals: Pair<Pair<Held, Long>, Array<BitActivity?>>? = null

    private fun scan(held: Held, fromTime: Int, toTime: Int, only: Message?): Array<BitActivity?> {
        val known = held.messages
        val result = arrayOfNulls<BitActivity>(known.size)
        val previous = arrayOfNulls<ByteArray>(known.size)
        val previousLength = IntArray(known.size)
        val wanted = only?.index ?: -1
        val frame = ByteArray(MAX_PAYLOAD)
        for (chunk in held.chunks) {
            val blob = chunk.blob.reader()
            for (i in 0 until chunk.size) {
                val m = chunk.message[i].toInt() and 0xFFFF
                if (m < known.size && (wanted < 0 || m == wanted)) flips(chunk, blob, frame, i, m, known, result, previous, previousLength, chunk.time[i] in fromTime..toTime)
            }
        }
        return result
    }

    /** Counts frame [i]'s bit flips against its message's frame before it, as [inside] the window or outside it. [frame] is room to read it into. */
    private fun flips(chunk: Chunk, blob: Bytes.Reader, frame: ByteArray, i: Int, m: Int, known: Array<Message>, result: Array<BitActivity?>, previous: Array<ByteArray?>,
                      previousLength: IntArray, inside: Boolean) {
        val start = chunk.start(i)
        val length = chunk.end[i] - start
        blob.get(start, frame, 0, length)
        val first = previous[m] == null
        val last = previous[m] ?: ByteArray(MAX_PAYLOAD).also { previous[m] = it }
        val activity = result[m] ?: BitActivity(known[m], MAX_PAYLOAD * 8).also { result[m] = it }
        val counts = if (inside) activity.inside else activity.outside
        if (inside) activity.frames++
        if (!first) {
            for (b in 0 until maxOf(length, previousLength[m])) {
                val current = if (b < length) frame[b].toInt() and 0xFF else 0
                val before = if (b < previousLength[m]) last[b].toInt() and 0xFF else 0
                var changed = (current xor before) and 0xFF
                while (changed != 0) {
                    counts[b * 8 + Integer.numberOfTrailingZeros(changed)]++
                    changed = changed and (changed - 1)
                }
            }
        }
        if (length < previousLength[m]) java.util.Arrays.fill(last, length, previousLength[m], 0)
        System.arraycopy(frame, 0, last, 0, length)
        previousLength[m] = length
    }

    /**
     * Bit flips of every message (those [only] marks, by message index, when given) in each of the windows
     * [starts]`[w]`..starts[w] + [span] (ascending; a frame in overlapping windows counts in each), and in all frames, in
     * one pass. `[m][w]` is null where message m had no flips in window w. Index = byte * 8 + bit, as in [bitActivity];
     * the counters are as long as the message's payload (longer when a longer frame flips past it), so read them with a bound.
     */
    fun windowFlips(starts: IntArray, span: Int, only: BooleanArray? = null): Pair<Array<IntArray?>, Array<Array<IntArray?>?>> {
        val held = held
        val known = held.messages
        val total = arrayOfNulls<IntArray>(known.size)
        val windows = arrayOfNulls<Array<IntArray?>>(known.size)
        val previous = arrayOfNulls<ByteArray>(known.size)
        val previousLength = IntArray(known.size)
        val frame = ByteArray(MAX_PAYLOAD)
        for (chunk in held.chunks) {
            val blob = chunk.blob.reader()
            for (i in 0 until chunk.size) {
                val m = chunk.message[i].toInt() and 0xFFFF
                if (m >= known.size || (only != null && (m >= only.size || !only[m]))) continue
                val start = chunk.start(i)
                val length = chunk.end[i] - start
                blob.get(start, frame, 0, length)
                val first = previous[m] == null
                val last = previous[m] ?: ByteArray(MAX_PAYLOAD).also { previous[m] = it; total[m] = IntArray(known[m].data.size.coerceAtLeast(1) * 8) }
                val t = chunk.time[i]
                // the latest window started by now; earlier ones still open overlap it, and count the flip too
                var w = java.util.Arrays.binarySearch(starts, t).let { if (it < 0) -it - 2 else it }
                if (w >= 0 && t > starts[w] + span) w = -1
                if (!first) {
                    for (b in 0 until maxOf(length, previousLength[m])) {
                        val current = if (b < length) frame[b].toInt() and 0xFF else 0
                        val before = if (b < previousLength[m]) last[b].toInt() and 0xFF else 0
                        var changed = (current xor before) and 0xFF
                        while (changed != 0) {
                            val bit = b * 8 + Integer.numberOfTrailingZeros(changed)
                            // a frame longer than the payload was when counting began: its counters grow to hold it
                            if (bit >= total[m]!!.size) total[m] = total[m]!!.copyOf(MAX_PAYLOAD * 8)
                            total[m]!![bit]++
                            var j = w
                            while (j >= 0 && t <= starts[j] + span) {
                                val inWindows = windows[m] ?: arrayOfNulls<IntArray>(starts.size).also { windows[m] = it }
                                var counts = inWindows[j] ?: IntArray(total[m]!!.size).also { inWindows[j] = it }
                                if (bit >= counts.size) counts = counts.copyOf(MAX_PAYLOAD * 8).also { inWindows[j] = it }
                                counts[bit]++
                                j--
                            }
                            changed = changed and (changed - 1)
                        }
                    }
                }
                if (length < previousLength[m]) java.util.Arrays.fill(last, length, previousLength[m], 0)
                System.arraycopy(frame, 0, last, 0, length)
                previousLength[m] = length
            }
        }
        return total to windows
    }

    /** Passes every held frame to [sink] in order, until it returns false. */
    fun replay(sink: FrameSink) {
        val held = held
        val known = held.messages
        val frame = ByteArray(MAX_PAYLOAD)
        for (chunk in held.chunks) {
            val blob = chunk.blob.reader()
            for (i in 0 until chunk.size) {
                val m = known.getOrNull(chunk.message[i].toInt() and 0xFFFF) ?: continue
                val start = chunk.start(i)
                val length = chunk.end[i] - start
                blob.get(start, frame, 0, length)
                if (!sink.frame(originMicros + chunk.time[i] * MICROS_PER_TICK, m.bus, m.id, frame, 0, length)) return
            }
        }
    }

    /** The payload every message had at each of a set of times: row k of message m is data[m][k * length[m] until (k + 1) * length[m]]. */
    class Snapshots(@JvmField val times: IntArray, @JvmField val messages: Array<Message>) {
        @JvmField val length = IntArray(messages.size) { messages[it].data.size }
        @JvmField val data = Array(messages.size) { ByteArray(times.size * length[it]) }
        /** False where the message had not been seen yet, or its frame had another length. */
        @JvmField val valid = Array(messages.size) { BooleanArray(times.size) }
    }

    /** One pass over the store; [times] must be ascending. */
    fun snapshots(times: IntArray): Snapshots {
        val held = held
        val result = Snapshots(times, held.messages)
        val count = result.messages.size
        val lastChunk = arrayOfNulls<Chunk>(count)
        val lastIndex = IntArray(count)
        var k = 0
        fun take() {
            for (m in 0 until count) {
                val chunk = lastChunk[m] ?: continue
                val start = chunk.start(lastIndex[m])
                val length = result.length[m]
                if (chunk.end[lastIndex[m]] - start != length) continue
                chunk.blob.get(start, result.data[m], k * length, length)
                result.valid[m][k] = true
            }
            k++
        }
        scan@ for (chunk in held.chunks) {
            for (i in 0 until chunk.size) {
                val t = chunk.time[i]
                while (k < times.size && times[k] < t) take()
                if (k == times.size) break@scan
                val m = chunk.message[i].toInt() and 0xFFFF
                if (m < count) { lastChunk[m] = chunk; lastIndex[m] = i }
            }
        }
        while (k < times.size) take()
        return result
    }

    /** Every held frame of one message: frame k is data[k * length until (k + 1) * length], shorter frames zero-padded. */
    class Payloads(@JvmField val times: IntArray, @JvmField val data: ByteArray, @JvmField val length: Int, @JvmField val size: Int)

    fun payloads(message: Message): Payloads {
        val length = message.data.size.coerceAtLeast(1)
        // its frame count, exact for a log; a live store may have dropped some, and frames may still arrive
        val capacity = minOf(message.count, (Int.MAX_VALUE / length).toLong()).toInt().coerceAtLeast(16)
        var times = IntArray(capacity)
        var data = ByteArray(capacity * length)
        var n = 0
        val wanted = message.index.toShort()
        for (chunk in chunks) {
            val blob = chunk.blob.reader()
            for (i in 0 until chunk.size) {
                if (chunk.message[i] != wanted) continue
                if (n == times.size) { times = times.copyOf(n * 2); data = data.copyOf(n * 2 * length) }
                val start = chunk.start(i)
                blob.get(start, data, n * length, minOf(length, chunk.end[i] - start))
                times[n++] = chunk.time[i]
            }
        }
        return Payloads(times, data, length, n)
    }

    /** Receives what [values] reads: request [request]'s value at [time] (ticks). */
    fun interface ValueSink {
        fun value(request: Int, time: Int, value: Double)
    }

    /**
     * The values of several signals, each (message, its DBC message for the page selector, signal) as [series] reads
     * it (frames too short, or of another page, left out), in time order, in one pass over the store.
     */
    fun values(requests: List<Triple<Message, DbcMessage, Signal>>, sink: ValueSink) {
        val held = held
        val known = held.messages
        // by message index: the requests about it
        val asked = arrayOfNulls<IntArray>(known.size)
        for ((r, request) in requests.withIndex()) {
            val m = request.first.index
            if (m < asked.size) asked[m] = (asked[m] ?: IntArray(0)) + r
        }
        val multiplexors = Array(requests.size) { r -> requests[r].third.takeIf { it.muxValue >= 0 }?.let { requests[r].second.multiplexor } }
        val frame = ByteArray(MAX_PAYLOAD)
        for (chunk in held.chunks) {
            val blob = chunk.blob.reader()
            for (i in 0 until chunk.size) {
                val m = chunk.message[i].toInt() and 0xFFFF
                val wanted = if (m < asked.size) asked[m] else null
                if (wanted == null) continue
                val start = chunk.start(i)
                val length = chunk.end[i] - start
                blob.get(start, frame, 0, length)
                val t = chunk.time[i]
                for (r in wanted) {
                    val signal = requests[r].third
                    if (!signal.fits(length)) continue
                    val multiplexor = multiplexors[r]
                    if (multiplexor != null && (!multiplexor.fits(length) || multiplexor.raw(frame, 0) != signal.muxValue.toLong())) continue
                    sink.value(r, t, signal.physical(signal.raw(frame, 0)))
                }
            }
        }
    }

    /** One row of the fixed view: what a message last sent, and how many frames it had sent by then. */
    class Latest(@JvmField val message: Message, @JvmField val time: Int, @JvmField val data: ByteArray, @JvmField val changed: Int, @JvmField val count: Long)

    /**
     * Every message's last frame at or before [time] (null: the newest, which needs no pass over the frames),
     * left out where [filter] rejects that frame. Ordered like [messages].
     */
    fun latest(time: Int?, filter: Filter? = null): List<Latest> {
        val held = held
        val known = held.messages
        val result = ArrayList<Latest>(known.size)
        fun add(message: Message, at: Int, data: ByteArray, changed: Int, count: Long) {
            if (filter == null || filter.test(message, at, data, 0, data.size, changed)) result += Latest(message, at, data, changed, count)
        }
        if (time == null) {
            for (message in known) add(message, message.lastTime, message.data, message.changed, message.count)
            return result
        }
        val all = held.chunks
        val position = IntArray(known.size) { -1 }
        val count = IntArray(known.size)
        scan@ for (c in all.indices) {
            val chunk = all[c]
            for (i in 0 until chunk.size) {
                if (chunk.time[i] > time) break@scan
                val m = chunk.message[i].toInt() and 0xFFFF
                if (m < known.size) { position[m] = c shl CHUNK_BITS or i; count[m]++ }
            }
        }
        for (m in known.indices) {
            if (position[m] < 0) continue
            val chunk = all[position[m] ushr CHUNK_BITS]
            val i = position[m] and CAPACITY - 1
            add(known[m], chunk.time[i], chunk.payload(i), chunk.changed[i].toInt() and 0xFF, count[m].toLong())
        }
        return result
    }

    /**
     * A frozen selection of held frames, oldest first: all of them, or those a filter let through.
     * [position] packs a row's place as chunk shl [CHUNK_BITS] or index, into [chunks].
     */
    class Rows internal constructor(@JvmField val chunks: Array<Chunk>, private val starts: IntArray?, private val picked: IntArray?, @JvmField val size: Int) {
        fun position(row: Int): Int {
            if (picked != null) return picked[row]
            var c = java.util.Arrays.binarySearch(starts!!, row)
            if (c < 0) c = -c - 2
            return c shl CHUNK_BITS or (row - starts[c])
        }

        fun time(row: Int): Int = position(row).let { chunks[it ushr CHUNK_BITS].time[it and CAPACITY - 1] }

        /** The last row at or before [time]; -1 when [time] is before the first row. */
        fun rowAt(time: Int): Int {
            var low = 0
            var high = size - 1
            var found = -1
            while (low <= high) {
                val middle = (low + high) ushr 1
                if (time(middle) <= time) { found = middle; low = middle + 1 } else high = middle - 1
            }
            return found
        }
    }

    /**
     * Keeps the rows passing [filter] up to date while frames arrive: an [update] reads only the frames added since
     * the one before, and starts over when the store was cleared or dropped its oldest chunk.
     */
    inner class RowScan(private val filter: Filter?) {
        private var scanned = emptyArray<Chunk>()
        private var picked = IntArray(0)
        private var count = 0
        private var doneChunk = 0
        private var doneIndex = 0

        @Synchronized
        fun update(): Rows {
            val held = held
            val all = held.chunks
            val sizes = IntArray(all.size) { all[it].size }
            if (filter == null) {
                val starts = IntArray(all.size)
                var total = 0
                for (c in all.indices) { starts[c] = total; total += sizes[c] }
                return Rows(all, starts, null, total)
            }
            // chunks dropped from the front since the last update: their rows go, the rest move down; a clear starts
            // over. A fresh array either way, as rows handed out earlier still read the old one
            val dropped = if (all.isEmpty()) -1 else scanned.indexOfFirst { it === all[0] }
            if (dropped < 0) { picked = IntArray(1024); count = 0; doneChunk = 0; doneIndex = 0 }
            else if (dropped > 0) {
                val kept = IntArray(maxOf(1024, count))
                var n = 0
                for (r in 0 until count) { val c = picked[r] ushr CHUNK_BITS; if (c >= dropped) kept[n++] = (c - dropped) shl CHUNK_BITS or (picked[r] and (1 shl CHUNK_BITS) - 1) }
                picked = kept; count = n
                if (doneChunk >= dropped) doneChunk -= dropped else { doneChunk = 0; doneIndex = 0 }
            }
            scanned = all
            val known = held.messages
            val frame = ByteArray(MAX_PAYLOAD)
            for (c in doneChunk until all.size) {
                val chunk = all[c]
                val blob = chunk.blob.reader()
                for (i in (if (c == doneChunk) doneIndex else 0) until sizes[c]) {
                    val m = chunk.message[i].toInt() and 0xFFFF
                    if (m >= known.size) continue
                    val start = chunk.start(i)
                    val length = chunk.end[i] - start
                    blob.get(start, frame, 0, length)
                    if (!filter.test(known[m], chunk.time[i], frame, 0, length, chunk.changed[i].toInt() and 0xFF)) continue
                    if (count == picked.size) picked = picked.copyOf(count * 2)
                    picked[count++] = c shl CHUNK_BITS or i
                }
            }
            if (all.isNotEmpty()) { doneChunk = all.size - 1; doneIndex = sizes[doneChunk] }
            return Rows(all, null, picked, count)
        }
    }

    /**
     * Why [filter] lets no held frame through, in words for the user: the first term that no frame meets, or the first
     * that no frame meets together with the terms before it. Null when frames do pass, or it is a single term.
     */
    fun whyEmpty(filter: Filter): String? {
        val terms = filter.terms
        if (terms.size < 2) return null
        val alone = BooleanArray(terms.size)
        val withEarlier = BooleanArray(terms.size)
        val held = held
        val known = held.messages
        val frame = ByteArray(MAX_PAYLOAD)
        for (chunk in held.chunks) {
            val blob = chunk.blob.reader()
            for (i in 0 until chunk.size) {
                val m = chunk.message[i].toInt() and 0xFFFF
                if (m >= known.size) continue
                val start = chunk.start(i)
                val length = chunk.end[i] - start
                blob.get(start, frame, 0, length)
                var all = true
                for (term in terms.indices) {
                    if (filter.test(term, known[m], chunk.time[i], frame, 0, length, chunk.changed[i].toInt() and 0xFF)) alone[term] = true else all = false
                    if (all) withEarlier[term] = true
                }
            }
        }
        val never = alone.indexOf(false)
        if (never >= 0) return "No frame matches ${terms[never]}"
        val broken = withEarlier.indexOf(false)
        return if (broken < 0) null else "No frame matches ${terms[broken]} together with ${terms.subList(0, broken).joinToString(" ")}"
    }

    /** [gaps]: start and end times (in pairs) of the stretches its bus sent nothing, so a plot doesn't draw a value across them. */
    class Series(@JvmField val times: FloatArray, @JvmField val values: FloatArray, @JvmField val size: Int, @JvmField val gaps: FloatArray = FloatArray(0))

    companion object {
        /** Sent frames are on this bus plus the car bus they went out on ([Message.sent]). */
        const val SENT_BUS = 128
        /** A merged recording's buses are numbered from here, merge by merge: bus 1 of the first merged log is 11, of the second 21. */
        const val MERGED_BUS = 10
        const val CHUNK_BITS = 18
        const val CAPACITY = 1 shl CHUNK_BITS
        /** What one [Chunk] takes from [allocate]: 8 payload bytes, time, message, end and the change mask, 19 bytes a frame. */
        const val CHUNK_BUFFER_BYTES = CAPACITY * 19L
        /** Where a chunk's arrays are kept: the heap here; the app sets memory outside its heap (shared memory). */
        @Volatile @JvmStatic var allocate: (Int) -> ByteBuffer = { ByteBuffer.allocate(it) }
        const val MAX_PAYLOAD = 64
        const val MICROS_PER_TICK = 100L
        const val TICKS_PER_SECOND = 10_000.0
        /** A clock past this (µs) counts as a date, not an uptime: no uptime runs 25 years. */
        private const val EPOCH_2001 = 978_307_200_000_000L
        /** Ticks with no frame on a bus that count as a gap in its data (2 s; the slowest periodic messages come every second). */
        const val GAP_TICKS = 20_000
    }
}
