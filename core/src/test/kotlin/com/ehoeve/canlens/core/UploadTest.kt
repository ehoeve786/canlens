package com.ehoeve.canlens.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadTest {
    /** GitHub's release API for one repository, in memory. */
    private class FakeGitHub : Http {
        class R(val id: Long, val tag: String, val assets: MutableList<Asset> = ArrayList())
        val releases = ArrayList<R>()
        var nextId = 100L
        var failWith: Int? = null
        /** Bytes GitHub keeps of an upload: a cut-off one stays as a "starter" asset of this size. */
        var keepOnly: Long? = null
        val calls = ArrayList<String>()

        fun release(tag: String, vararg assets: Asset) = R(nextId++, tag, assets.toMutableList()).also { releases += it }

        private fun json(a: Asset) = Json.obj("id" to a.id.toString(), "name" to Json.str(a.name), "size" to a.size.toString(), "state" to Json.str(a.state))
        private fun json(r: R) = Json.obj("id" to r.id.toString(), "tag_name" to Json.str(r.tag))

        override fun send(method: String, url: String, headers: Map<String, String>, length: Long, body: ((OutputStream) -> Unit)?): HttpReply {
            calls += "$method $url"
            assertEquals("Bearer t0ken", headers["Authorization"])
            failWith?.let { return HttpReply(it, """{"message":"nope"}""") }
            val path = url.substringAfter(".com/repos/owner/logs").substringBefore('?')
            val page = Regex("[?&]page=(\\d+)").find(url)?.groupValues?.get(1)?.toInt() ?: 1
            fun paged(items: List<String>) = HttpReply(200, Json.arr(*items.drop((page - 1) * 100).take(100).toTypedArray()))
            return when {
                method == "GET" && path == "/releases" -> paged(releases.map(::json))
                method == "POST" && path == "/releases" -> {
                    val tag = Json.parse(String(ByteArrayOutputStream().also { body!!(it) }.toByteArray())).asObj!!["tag_name"]!!.asStr!!
                    if (releases.any { it.tag == tag }) HttpReply(422, "{}") else HttpReply(201, json(release(tag)))
                }
                method == "GET" && Regex("/releases/\\d+/assets").matches(path) ->
                    paged(releases.first { it.id == path.split('/')[2].toLong() }.assets.map(::json))
                method == "GET" && path.startsWith("/releases/assets/") -> {
                    val id = path.substringAfterLast('/').toLong()
                    releases.flatMap { it.assets }.firstOrNull { it.id == id }?.let { HttpReply(200, json(it)) } ?: HttpReply(404, "{}")
                }
                method == "DELETE" && path.startsWith("/releases/assets/") -> {
                    val id = path.substringAfterLast('/').toLong()
                    releases.forEach { r -> r.assets.removeAll { it.id == id } }
                    HttpReply(204, "")
                }
                method == "POST" && url.startsWith("https://uploads.github.com/") -> {
                    val r = releases.first { it.id == path.split('/')[2].toLong() }
                    val name = url.substringAfter("name=")
                    if (r.assets.any { it.name == name }) return HttpReply(422, "{}")
                    val bytes = ByteArrayOutputStream().also { body!!(it) }.size().toLong()
                    assertEquals(length, bytes)
                    val kept = keepOnly
                    val a = Asset(nextId++, name, kept ?: bytes, if (kept == null) "uploaded" else "starter")
                    r.assets += a
                    if (kept != null) HttpReply(502, "{}") else HttpReply(201, json(a))
                }
                else -> HttpReply(404, """{"message":"Not Found"}""")
            }
        }
    }

    private class FakeFiles(vararg files: LocalFile) : UploadFiles {
        val files = files.toMutableList()
        var refuseDelete = false
        override fun list() = files.toList()
        override fun open(file: LocalFile): InputStream = ByteArray(file.size.toInt()).inputStream()
        override fun delete(file: LocalFile) = !refuseDelete && files.remove(file)
    }

    private fun file(name: String, size: Long = 10, folder: String = "comma/rec") = LocalFile(name, "Download/CANLens/$folder/", name, size)
    private fun uploader(gh: FakeGitHub, files: FakeFiles) = RecordingUploader(GitHubReleases("owner/logs", "t0ken", gh), files) { 2026 to 12 }

    @Test
    fun wantsRecordingsOnly() {
        assertTrue(RecordingUpload.wanted("Download/CANLens/comma/can-log-comma-1/", "can-log-comma-1.log.zst", 5))
        assertTrue(RecordingUpload.wanted("Download/CANLens/dashkit/x", "dashkit-log-1.log", 5))
        assertTrue(RecordingUpload.wanted("Download/CANLens/merged/", "drive.zip", 5))
        assertTrue(RecordingUpload.wanted("Download/CANLens/comma/r/", "a.csv", 5))
        assertFalse("raw rlogs stay", RecordingUpload.wanted("Download/CANLens/comma-rlogs/r/", "rlog.zst", 5))
        assertFalse("empty: GitHub refuses it", RecordingUpload.wanted("Download/CANLens/comma/r/", "a.log.zst", 0))
        assertFalse(RecordingUpload.wanted("Download/CANLens/", "api-token.txt", 5))
        assertFalse(RecordingUpload.wanted("Download/CANLens/dbc/", "car.dbc", 5))
        assertFalse("half-written", RecordingUpload.wanted("Download/CANLens/comma/r/", "a.log.zst.part", 5))
        assertFalse("GitHub would rename it", RecordingUpload.wanted("Download/CANLens/comma/r/", "a b.log", 5))
        assertFalse(RecordingUpload.wanted("Pictures/CANLens/comma/r/", "a.log", 5))
    }

    @Test
    fun tagsRollOverByMonthAndLetter() {
        assertEquals("recordings-2026-12", RecordingUpload.nextTag(listOf("recordings"), 2026, 12))
        assertEquals("recordings-2026-12-b", RecordingUpload.nextTag(listOf("recordings", "recordings-2026-12"), 2026, 12))
        assertEquals("recordings-2026-12-c", RecordingUpload.nextTag(listOf("recordings-2026-12", "recordings-2026-12-b"), 2026, 12))
        assertEquals("recordings-2027-01", RecordingUpload.nextTag(listOf("recordings-2026-12-b"), 2027, 1))
        assertEquals(listOf("recordings", "recordings-2026-12", "recordings-2026-12-b", "recordings-2027-01"),
            RecordingUpload.ordered(listOf("recordings-2027-01", "recordings-2026-12-b", "latest", "recordings", "recordings-2026-12")))
        assertTrue(RecordingUpload.hasRoom(989))
        assertFalse(RecordingUpload.hasRoom(990))
        assertTrue(RecordingUpload.validRepo("ehoeve786/canlens-logs"))
        assertFalse(RecordingUpload.validRepo("ehoeve786/canlens-logs/../x"))
    }

    @Test
    fun uploadsChecksThenDeletes() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("b.log.zst", 20), file("a.log.zst", 10), file("rlog.zst", 5, "comma-rlogs/r"))
        val r = uploader(gh, files).run(busy = emptySet())
        assertNull(r.problem)
        assertEquals(listOf("a.log.zst", "b.log.zst"), r.uploaded)
        assertEquals(listOf("a.log.zst", "b.log.zst"), r.deleted)
        assertEquals(listOf("rlog.zst"), files.files.map { it.name })
        assertEquals(listOf(10L, 20L), gh.releases[0].assets.map { it.size })
    }

    @Test
    fun leavesFilesBeingWritten() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("open.log.zst"), file("done.log.zst"))
        val r = uploader(gh, files).run(busy = setOf("open.log.zst"))
        assertEquals(listOf("done.log.zst"), r.uploaded)
        assertEquals(listOf("open.log.zst"), files.files.map { it.name })
    }

    @Test
    fun onlyDeletesWhatGitHubHoldsWhole() {
        val gh = FakeGitHub().apply { release("recordings", Asset(1, "same.log", 10, "uploaded"), Asset(2, "other.log", 99, "uploaded")) }
        val files = FakeFiles(file("same.log", 10), file("other.log", 10))
        val r = uploader(gh, files).run(emptySet())
        assertEquals(emptyList<String>(), r.uploaded)
        assertEquals(listOf("same.log"), r.deleted)
        assertEquals(listOf("other.log"), r.conflicts)
        assertEquals(listOf("other.log"), files.files.map { it.name })
        assertFalse(gh.calls.any { it.startsWith("POST https://uploads") })
    }

    @Test
    fun aCutOffUploadKeepsTheFileAndIsSentAgain() {
        val gh = FakeGitHub().apply { release("recordings"); keepOnly = 4 }
        val files = FakeFiles(file("a.log", 10))
        val first = uploader(gh, files).run(emptySet())
        assertTrue(first.retry)
        assertEquals(1, files.files.size)
        assertEquals("starter", gh.releases[0].assets.single().state)
        gh.keepOnly = null
        val second = uploader(gh, files).run(emptySet())
        assertNull(second.problem)
        assertEquals(listOf("a.log"), second.deleted)
        assertEquals(Asset(gh.releases[0].assets.single().id, "a.log", 10, "uploaded"), gh.releases[0].assets.single())
    }

    @Test
    fun aFullReleaseStartsTheNextOne() {
        val gh = FakeGitHub()
        val full = gh.release("recordings", *Array(989) { Asset(it + 1000L, "old$it.log", 1, "uploaded") })
        gh.release("recordings-2026-12", *Array(990) { Asset(it + 5000L, "dec$it.log", 1, "uploaded") })
        val files = FakeFiles(file("x.log"), file("y.log"))
        val r = uploader(gh, files).run(emptySet())
        assertNull(r.problem)
        assertEquals(989, full.assets.size)
        val made = gh.releases.last()
        assertEquals("recordings-2026-12-b", made.tag)
        assertEquals(listOf("x.log", "y.log"), made.assets.map { it.name })
    }

    @Test
    fun theFirstFullReleaseGoesToTheMonth() {
        val gh = FakeGitHub()
        gh.release("recordings", *Array(990) { Asset(it + 1000L, "old$it.log", 1, "uploaded") })
        val r = uploader(gh, FakeFiles(file("x.log"))).run(emptySet())
        assertNull(r.problem)
        assertEquals("recordings-2026-12", gh.releases.last().tag)
    }

    @Test
    fun aRefusedTokenIsNotRetried() {
        val gh = FakeGitHub().apply { release("recordings"); failWith = 401 }
        val files = FakeFiles(file("a.log"))
        val r = uploader(gh, files).run(emptySet())
        assertFalse(r.retry)
        assertTrue(r.problem!!.contains("token"))
        assertEquals(1, files.files.size)
    }

    @Test
    fun gitHubTroubleIsRetried() {
        val gh = FakeGitHub().apply { release("recordings"); failWith = 503 }
        val r = uploader(gh, FakeFiles(file("a.log"))).run(emptySet())
        assertTrue(r.retry)
    }

    @Test
    fun aPhoneThatKeepsTheCopySaysSo() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("a.log")).apply { refuseDelete = true }
        val r = uploader(gh, files).run(emptySet())
        assertEquals(listOf("a.log"), r.uploaded)
        assertEquals(listOf("a.log"), r.kept)
    }

    @Test
    fun stopsWhenAsked() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("a.log"), file("b.log"))
        var n = 0
        val r = uploader(gh, files).run(emptySet(), stop = { n++ > 0 })
        assertTrue(r.stopped)
        assertEquals(listOf("a.log"), r.uploaded)
    }

    @Test
    fun progressCountsBytesAndTheQueue() {
        val gh = FakeGitHub().apply { release("recordings", Asset(1, "taken.log", 7, "uploaded"), Asset(2, "clash.log", 9, "uploaded")) }
        val files = FakeFiles(file("big.log", 600 * 1024), file("taken.log", 7), file("clash.log", 3))
        val seen = ArrayList<UploadProgress>()
        uploader(gh, files).run(emptySet()) { seen += it }
        val bar = seen.filter { it.file == "big.log" }
        assertEquals(listOf(0L, 256L * 1024, 512L * 1024, 600L * 1024), bar.map { it.sent })
        assertTrue(bar.all { it.total == 600L * 1024 })
        assertEquals(1f, bar.last().fraction)
        val last = seen.last()
        assertEquals(2, last.done)
        assertEquals(0, last.waiting)
        assertEquals(listOf("clash.log"), last.failed)
    }

    @Test
    fun aFailureNamesTheFile() {
        val gh = FakeGitHub().apply { release("recordings"); keepOnly = 1 }
        val seen = ArrayList<UploadProgress>()
        uploader(gh, FakeFiles(file("a.log"))).run(emptySet()) { seen += it }
        assertEquals(listOf("a.log"), seen.last().failed)
    }

    @Test
    fun splitSizes() {
        assertEquals(25L shl 20, RecordingUpload.splitBytes(25))
        assertEquals(100L shl 20, RecordingUpload.splitBytes(100))
        assertEquals(2000L shl 20, RecordingUpload.splitBytes(0))
        assertEquals("unknown: the default", 100L shl 20, RecordingUpload.splitBytes(7))
    }

    @Test
    fun nothingWaitingCallsNothing() {
        val gh = FakeGitHub()
        uploader(gh, FakeFiles()).run(emptySet())
        assertEquals(emptyList<String>(), gh.calls)
    }
}

class CopyExactlyTest {
    @Test
    fun cutsAGrownFile() {
        val out = java.io.ByteArrayOutputStream()
        copyExactly(ByteArray(100_000) { it.toByte() }.inputStream(), out, 70_000)
        assertEquals(70_000, out.size())
    }

    @Test(expected = java.io.IOException::class)
    fun failsOnAShrunkFile() {
        copyExactly(ByteArray(10).inputStream(), java.io.ByteArrayOutputStream(), 11)
    }
}
