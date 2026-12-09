package com.ehoeve.canlens

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehoeve.canlens.core.FrameSink
import com.ehoeve.canlens.core.LogReader
import com.github.luben.zstd.ZstdInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The real [Recorder] fed by a fake CAN source: files in MediaStore, zstd, split by size, device log beside them. */
@RunWith(AndroidJUnit4::class)
class RecorderTest {
    private val source = "dashkit"
    private var folder: String? = null

    @After fun cleanUp() { folder?.let(TestStore::delete) }

    @Test fun splitsByCompressedSizeAndKeepsEveryFrame() {
        val ended = CountDownLatch(1)
        var problem: String? = "not ended"
        val files = ArrayList<String>()
        // the real setting is 25 MiB or more; a small split keeps the test short (owner's call)
        val rec = Recorder(TestStore.context, source, onFile = { _, name, _ -> synchronized(files) { files += name } },
            onEnd = { problem = it; ended.countDown() }, maxFileBytes = SPLIT)
        folder = rec.folder
        val random = Random(1)
        val data = ByteArray(8)
        var written = 0
        // File names have one-second resolution. Each chunk is less than a split, so a file started during a chunk
        // can't fill up before the next chunk, which comes more than a second later.
        repeat(CHUNKS) {
            Thread.sleep(1_100)
            repeat(FRAMES_PER_CHUNK) {
                random.nextBytes(data)
                rec.write(0, 0x100 + (written % 16), data, 0, 8)
                written++
            }
        }
        rec.note("dashkit", "V,emulator test build")
        TestStore.waitFor(5_000, "first file listed as pending while recording") { TestStore.list(rec.folder).any { it.pending } }
        rec.close()
        assertTrue("recorder ended", ended.await(60, TimeUnit.SECONDS))
        assertNull(problem)

        val listed = TestStore.list(rec.folder)
        val logs = listed.filter { it.name.startsWith("can-log-$source-") }
        assertTrue("split into ≥ 2 files, got ${logs.map { it.name }}", logs.size >= 2)
        assertEquals(synchronized(files) { files.sorted() }, logs.map { it.name })
        assertTrue("no MediaStore duplicate suffix: ${logs.map { it.name }}", logs.all { it.name.matches(Regex("can-log-$source-\\d{4}-\\d{2}-\\d{2}-\\d{6}\\.log\\.zst")) })
        assertFalse("nothing left pending", listed.any { it.pending })

        var frames = 0
        var last = Long.MIN_VALUE
        logs.forEachIndexed { i, entry ->
            val bytes = TestStore.read(entry.uri)
            // every file but the last was closed because it reached the split size
            if (i < logs.lastIndex) assertTrue("${entry.name}: ${bytes.size} bytes < split", bytes.size >= SPLIT)
            assertEquals("zstd magic", 0x28, bytes[0].toInt() and 0xFF)
            LogReader.read(ZstdInputStream(bytes.inputStream()), FrameSink { time, _, _, _, _, length ->
                assertTrue("time order across files", time >= last)
                assertEquals(8, length)
                last = time
                frames++
                true
            })
        }
        assertEquals("every frame in exactly one file", written, frames)

        val device = listed.single { it.name.startsWith("dashkit-log-") }
        assertTrue(String(TestStore.read(device.uri)).trimEnd().endsWith("V,emulator test build"))
    }

    private companion object {
        const val SPLIT = 256L * 1024
        // random payloads hardly compress: 8–15 bytes a frame, so a chunk is about half a split
        const val FRAMES_PER_CHUNK = 14_000
        const val CHUNKS = 6
    }
}
