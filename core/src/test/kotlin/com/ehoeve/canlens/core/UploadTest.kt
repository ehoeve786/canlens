package com.ehoeve.canlens.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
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
        /** A successful upload is stored with no digest. */
        var omitDigest = false
        var repoCode = 200
        var repoPrivate = true
        /** Names GitHub rejects with a 422 that is not `already_exists`. */
        var reject = setOf<String>()
        /** Names that answer `already_exists` and are then listed as this asset. */
        val planted = HashMap<String, Asset>()
        /** Names that answer `already_exists` and are not listed afterwards. */
        var ghosts = setOf<String>()
        /** State stored for a 201 upload. */
        var uploadState = "uploaded"
        val calls = ArrayList<String>()

        fun release(tag: String, vararg assets: Asset) = R(nextId++, tag, assets.toMutableList()).also { releases += it }

        private fun json(a: Asset): String {
            val parts = ArrayList<String>()
            parts += "\"id\":${a.id}"
            parts += "\"name\":${Json.str(a.name)}"
            parts += "\"size\":${a.size}"
            parts += "\"state\":${Json.str(a.state)}"
            if (a.digest != null) parts += "\"digest\":${Json.str(a.digest)}"
            if (a.updatedAt != null) parts += "\"updated_at\":${Json.str(java.time.Instant.ofEpochMilli(a.updatedAt).toString())}"
            return "{" + parts.joinToString(",") + "}"
        }
        private fun json(r: R) = Json.obj("id" to r.id.toString(), "tag_name" to Json.str(r.tag))

        override fun send(method: String, url: String, headers: Map<String, String>, length: Long, body: ((OutputStream) -> Unit)?): HttpReply {
            calls += "$method $url"
            assertEquals("Bearer t0ken", headers["Authorization"])
            failWith?.let { return HttpReply(it, """{"message":"nope"}""") }
            val path = url.substringAfter(".com/repos/owner/logs").substringBefore('?')
            val page = Regex("[?&]page=(\\d+)").find(url)?.groupValues?.get(1)?.toInt() ?: 1
            fun paged(items: List<String>) = HttpReply(200, Json.arr(*items.drop((page - 1) * 100).take(100).toTypedArray()))
            return when {
                method == "GET" && path.isEmpty() -> when (repoCode) {
                    200 -> HttpReply(200, """{"private":$repoPrivate}""")
                    else -> HttpReply(repoCode, """{"message":"Not Found"}""")
                }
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
                    val name = URLDecoder.decode(url.substringAfter("name=").substringBefore('&'), "UTF-8")
                    if (name in reject) return HttpReply(422, """{"message":"already exists in the name","errors":[{"code":"invalid"}]}""")
                    if (name in ghosts) return HttpReply(422, """{"message":"Validation Failed","errors":[{"code":"already_exists","field":"name"}]}""")
                    planted[name]?.let { plantedAsset ->
                        if (r.assets.none { it.name == name }) r.assets += plantedAsset
                        return HttpReply(422, """{"message":"Validation Failed","errors":[{"code":"already_exists","field":"name"}]}""")
                    }
                    if (r.assets.any { it.name == name }) return HttpReply(422, """{"message":"Validation Failed","errors":[{"code":"already_exists","field":"name"}]}""")
                    val data = ByteArrayOutputStream().also { body!!(it) }.toByteArray()
                    assertEquals(length, data.size.toLong())
                    val kept = keepOnly
                    val digest = if (kept != null || omitDigest) null else "sha256:" + hashStream(data.inputStream()).first
                    // a cut-off is already old, so the next pass may replace it; a fresh one is a separate case
                    val a = Asset(nextId++, name, kept ?: data.size.toLong(), if (kept == null) uploadState else "starter", digest, updatedAt = if (kept == null) null else 0L)
                    r.assets += a
                    if (kept != null) HttpReply(502, "{}") else HttpReply(201, json(a))
                }
                else -> HttpReply(404, """{"message":"Not Found"}""")
            }
        }
    }

    private class FakeFiles(vararg files: LocalFile) : UploadFiles {
        val current = files.associateBy { it.name }.toMutableMap()
        var refuseDelete = false
        /** Each stat() moves these, as a MediaStore rescan does, without touching the bytes. */
        var driftGeneration = false
        var driftModified = false
        /** stat() reports this size instead of the file's, when set. */
        var statSize: Long? = null
        /** stat() reports pending, when set. */
        var statPending: Boolean? = null
        /** Applied when the file is read: the stat seen at the next check. */
        val changed = HashMap<String, (LocalFile) -> LocalFile>()
        /** Bytes returned on the second read of a file (a rewrite of the same length). */
        var secondRead: ByteArray? = null
        var deleteCalls = 0
        val opened = ArrayList<String>()
        /** After a read, so a test can move the busy set between upload and delete. */
        var afterRead: (String) -> Unit = {}

        val files: List<LocalFile> get() = current.values.toList()

        override fun list() = current.values.toList()
        override fun stat(file: LocalFile): FileStamp? {
            val cur = current[file.name] ?: return null
            val next = cur.copy(
                size = statSize ?: cur.size,
                modified = cur.modified + if (driftModified) 1 else 0,
                generation = cur.generation + if (driftGeneration) 1 else 0,
                pending = statPending ?: cur.pending,
            )
            if (driftModified || driftGeneration) current[file.name] = cur.copy(modified = next.modified, generation = next.generation)
            return next.stamp()
        }
        override fun open(file: LocalFile): InputStream {
            opened += file.name
            val again = secondRead?.takeIf { opened.count { it == file.name } > 1 }
            val data = again ?: bytesFor(file.size.toInt())
            changed[file.name]?.let { current[file.name] = it(current.getValue(file.name)) }
            return object : InputStream() {
                private val raw = data.inputStream()
                private var told = false
                private fun tell() { if (!told) { told = true; afterRead(file.name) } }
                override fun read(): Int { tell(); return raw.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int { tell(); return raw.read(b, off, len) }
            }
        }
        override fun delete(file: LocalFile): Boolean {
            deleteCalls++
            if (refuseDelete) return false
            val now = stat(file) ?: return false
            // date and generation may have moved; only a new size or pending flag refuses
            if (!now.sameContent(file.stamp())) return false
            return current.remove(file.name) != null
        }
    }

    private fun file(name: String, size: Long = 10, folder: String = "comma/rec", modified: Long = 0, generation: Long = 0, pending: Boolean = false) =
        LocalFile(name, "Download/CANLens/$folder/", name, size, modified, generation, pending)

    private fun uploader(gh: FakeGitHub, files: FakeFiles, attempts: AttemptLog = MemoryAttempts(), now: () -> Long = { NOW }) =
        RecordingUploader(GitHubReleases("owner/logs", "t0ken", gh), files, { 2026 to 12 }, attempts, now)

    private fun uploadsOf(gh: FakeGitHub, name: String) = gh.calls.count { it.startsWith("POST https://uploads.github.com/") && it.contains("name=$name") }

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
        assertFalse("not a repository: changes the API path", RecordingUpload.validRepo("ehoeve786/.."))
        assertFalse(RecordingUpload.validRepo("ehoeve786/."))
        assertTrue(RecordingUpload.validRepo("ehoeve786/.dotfiles"))
    }

    @Test
    fun namesGitHubWouldRenameAreLeft() {
        assertFalse("leading dot", RecordingUpload.wanted("Download/CANLens/comma/r/", ".a.log.zst", 5))
        assertFalse("MediaStore duplicate", RecordingUpload.wanted("Download/CANLens/comma/r/", "a (1).log.zst", 5))
        assertTrue(RecordingUpload.wanted("Download/CANLens/comma/r/", "a.log.zst", 5))
    }

    @Test
    fun repliesAreCapped() {
        assertEquals(10, readCapped(ByteArray(10).inputStream(), cap = 10).size)
        val e = runCatching { readCapped(ByteArray(11).inputStream(), cap = 10) }.exceptionOrNull()
        assertTrue(e is java.io.IOException)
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
        assertEquals(digestFor(10), gh.releases[0].assets[0].digest)
        assertEquals(digestFor(20), gh.releases[0].assets[1].digest)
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
        val gh = FakeGitHub().apply {
            release("recordings",
                Asset(1, "same.log", 10, "uploaded", digestFor(10)),
                Asset(2, "other.log", 99, "uploaded", digestFor(10)))
        }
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
        val asset = gh.releases[0].assets.single()
        assertEquals("a.log", asset.name)
        assertEquals(10L, asset.size)
        assertEquals("uploaded", asset.state)
        assertEquals(digestFor(10), asset.digest)
    }

    @Test
    fun aFullReleaseStartsTheNextOne() {
        val gh = FakeGitHub()
        val full = gh.release("recordings", *Array(989) { Asset(it + 1000L, "old$it.log", 1, "uploaded", digestFor(1)) })
        gh.release("recordings-2026-12", *Array(990) { Asset(it + 5000L, "dec$it.log", 1, "uploaded", digestFor(1)) })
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
        gh.release("recordings", *Array(990) { Asset(it + 1000L, "old$it.log", 1, "uploaded", digestFor(1)) })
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
        val gh = FakeGitHub().apply {
            release("recordings",
                Asset(1, "taken.log", 7, "uploaded", digestFor(7)),
                Asset(2, "clash.log", 9, "uploaded", digestFor(3)))
        }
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

    @Test
    fun aChangedSizeIsNotDeleted() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("a.log", 10, modified = 5, generation = 3))
        files.changed["a.log"] = { it.copy(size = it.size + 1) }
        val r = uploader(gh, files).run(emptySet())
        assertEquals(emptyList<String>(), r.deleted)
        assertEquals(emptyList<String>(), r.uploaded)
        assertEquals(0, files.deleteCalls)
        assertEquals(1, files.files.size)
        assertTrue(gh.releases[0].assets.isEmpty())
        assertTrue(r.retry)
        assertEquals(listOf("a.log (changed while checking)"), r.skipped)
        assertEquals("left 1 for the next pass: a.log (changed while checking)", RecordingUpload.skippedStatus(r.skipped))
    }

    @Test
    fun aSameSizeRewriteAfterTheUploadIsNotDeleted() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("a.log", 10, modified = 5, generation = 3))
        files.secondRead = ByteArray(10) { 1 }
        val r = uploader(gh, files).run(emptySet())
        assertEquals(emptyList<String>(), r.deleted)
        assertEquals(emptyList<String>(), r.uploaded)
        assertEquals(1, files.files.size)
        assertTrue(gh.releases[0].assets.isEmpty())
        assertEquals(listOf("a.log (changed while checking)"), r.skipped)
    }

    /**
     * The stuck file: every stat sees a new date or generation (a rescan after the listing, and again after the
     * upload reads the file) while the bytes stay. The asset must remain and the phone copy must go.
     */
    @Test
    fun aRescanOfDateOrGenerationStillKeepsTheUpload() {
        val name = "can-log-comma-2026-12-08-102045.log.zst"
        for ((gen, date) in listOf(true to false, false to true)) {
            val gh = FakeGitHub().apply { release("recordings") }
            val files = FakeFiles(file(name, 48, modified = 5, generation = 3))
            files.driftGeneration = gen
            files.driftModified = date
            val r = uploader(gh, files).run(emptySet())
            assertNull(r.problem)
            assertEquals(listOf(name), r.uploaded)
            assertEquals(listOf(name), r.deleted)
            assertEquals(emptyList<String>(), r.skipped)
            assertTrue(gh.calls.none { it.startsWith("DELETE") })
            assertEquals(digestFor(48), gh.releases[0].assets.single().digest)
            val again = uploader(gh, files).run(emptySet())
            assertEquals(emptyList<String>(), again.uploaded)
            assertEquals(emptyList<String>(), again.skipped)
            assertEquals(1, gh.releases[0].assets.size)
        }
    }

    @Test
    fun eachSkipSaysWhy() {
        val busyGh = FakeGitHub().apply { release("recordings") }
        var listed = false
        // in the listing it is finished; the recorder opens it again before this file is sent
        val busy = uploader(busyGh, FakeFiles(file("open.log"))).run(busy = {
            if (!listed) { listed = true; emptySet() } else setOf("open.log")
        })
        assertEquals(listOf("open.log (busy)"), busy.skipped)
        assertTrue(busyGh.releases[0].assets.isEmpty())

        val grew = FakeGitHub().apply { release("recordings") }
        val grewFiles = FakeFiles(file("grew.log", 10))
        grewFiles.statSize = 11
        val grewResult = uploader(grew, grewFiles).run(emptySet())
        assertEquals(listOf("grew.log (changed while checking)"), grewResult.skipped)
        assertTrue(grew.calls.none { it.startsWith("POST https://uploads") })

        val pending = FakeGitHub().apply { release("recordings") }
        val pendingFiles = FakeFiles(file("back.log"))
        pendingFiles.statPending = true
        assertEquals(listOf("back.log (busy)"), uploader(pending, pendingFiles).run(emptySet()).skipped)

        val fresh = FakeGitHub().apply {
            release("recordings", Asset(1, "open.log", 4, "open", digest = null, updatedAt = NOW - 60_000))
        }
        assertEquals(listOf("open.log (upload in progress on GitHub)"), uploader(fresh, FakeFiles(file("open.log"))).run(emptySet()).skipped)

        val ghost = FakeGitHub().apply { release("recordings"); ghosts = setOf("taken.log") }
        val ghostResult = uploader(ghost, FakeFiles(file("taken.log"))).run(emptySet())
        assertEquals(listOf("taken.log (name taken but not found)"), ghostResult.skipped)
        assertTrue(ghost.releases[0].assets.isEmpty())
        assertTrue(ghostResult.retry)

        val unverified = FakeGitHub().apply { release("recordings"); uploadState = "processing" }
        val unverifiedFiles = FakeFiles(file("slow.log"))
        val unverifiedResult = uploader(unverified, unverifiedFiles).run(emptySet())
        assertEquals(listOf("slow.log (not verified)"), unverifiedResult.skipped)
        assertEquals("processing", unverified.releases[0].assets.single().state)
        assertEquals(listOf("slow.log"), unverifiedFiles.files.map { it.name })
        assertTrue(unverified.calls.none { it.startsWith("DELETE") })
    }

    @Test
    fun pendingFilesAreSkipped() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("open.log", pending = true), file("done.log"))
        val r = uploader(gh, files).run(emptySet())
        assertEquals(listOf("done.log"), r.uploaded)
        assertEquals(listOf("done.log"), r.deleted)
        assertEquals(listOf("open.log"), files.files.map { it.name })
        assertFalse(r.retry)
    }

    @Test
    fun digestMustMatchBeforeDelete() {
        val match = Asset(1, "match.log", 10, "uploaded", digestFor(10))
        val miss = Asset(2, "miss.log", 10, "uploaded", "sha256:" + "ab".repeat(32))
        val none = Asset(3, "none.log", 10, "uploaded", digest = null)
        val gh = FakeGitHub().apply { release("recordings", match, miss, none) }
        val files = FakeFiles(file("match.log"), file("miss.log"), file("none.log"))
        val r = uploader(gh, files).run(emptySet())
        assertEquals(listOf("match.log"), r.deleted)
        assertEquals(listOf("miss.log", "none.log"), r.conflicts)
        assertEquals(listOf("miss.log", "none.log"), files.files.map { it.name }.sorted())
        assertEquals(0, uploadsOf(gh, "match.log"))
    }

    @Test
    fun anUploadWithoutADigestIsNotDeleted() {
        val gh = FakeGitHub().apply { release("recordings"); omitDigest = true }
        val files = FakeFiles(file("a.log"))
        val r = uploader(gh, files).run(emptySet())
        assertEquals(emptyList<String>(), r.deleted)
        assertEquals(listOf("a.log"), r.conflicts)
        assertEquals(1, files.files.size)
        assertNull(gh.releases[0].assets.single().digest)
    }

    @Test
    fun alreadyExistsUsesTheDigest() {
        val gh = FakeGitHub().apply { release("recordings") }
        gh.planted["match.log"] = Asset(1, "match.log", 10, "uploaded", digestFor(10))
        gh.planted["miss.log"] = Asset(2, "miss.log", 10, "uploaded", "sha256:" + "cd".repeat(32))
        val files = FakeFiles(file("match.log"), file("miss.log"))
        val r = uploader(gh, files).run(emptySet())
        assertNull(r.problem)
        assertEquals(listOf("match.log"), r.deleted)
        assertEquals(listOf("miss.log"), r.conflicts)
        assertEquals(listOf("miss.log"), files.files.map { it.name })
        assertEquals(1, uploadsOf(gh, "match.log"))
        assertEquals(1, uploadsOf(gh, "miss.log"))
    }

    @Test
    fun other422SkipsTheFileAndTheCapHolds() {
        val gh = FakeGitHub().apply { release("recordings"); reject = setOf("bad.log") }
        val files = FakeFiles(file("bad.log"), file("good.log"))
        val attempts = MemoryAttempts()
        val up = uploader(gh, files, attempts)
        val first = up.run(emptySet())
        assertNull(first.problem)
        assertEquals(listOf("good.log"), first.uploaded)
        assertEquals(listOf("good.log"), first.deleted)
        assertEquals(listOf("bad.log"), first.failed)
        assertTrue(first.retry)
        assertEquals(1, attempts.count("bad.log"))
        assertEquals(1, uploadsOf(gh, "bad.log"))
        repeat(RecordingUpload.FILE_ATTEMPTS - 1) { up.run(emptySet()) }
        assertEquals(RecordingUpload.FILE_ATTEMPTS, attempts.count("bad.log"))
        assertEquals(RecordingUpload.FILE_ATTEMPTS, uploadsOf(gh, "bad.log"))
        val capped = up.run(emptySet())
        assertEquals(listOf("bad.log"), capped.failed)
        assertFalse(capped.retry)
        assertEquals(RecordingUpload.FILE_ATTEMPTS, uploadsOf(gh, "bad.log"))
        assertEquals(RecordingUpload.FILE_ATTEMPTS, attempts.count("bad.log"))
        assertEquals(1, files.files.size)
    }

    @Test
    fun aFreshOpenAssetIsKeptAndAStaleOneIsReplaced() {
        val fresh = FakeGitHub().apply {
            release("recordings", Asset(1, "a.log", 4, "open", digest = null, updatedAt = NOW - 60_000))
        }
        val freshFiles = FakeFiles(file("a.log"))
        val skipped = uploader(fresh, freshFiles).run(emptySet())
        assertEquals(emptyList<String>(), skipped.deleted)
        assertEquals(emptyList<String>(), skipped.uploaded)
        assertEquals(listOf("a.log (upload in progress on GitHub)"), skipped.skipped)
        assertTrue(skipped.retry)
        assertEquals("open", fresh.releases[0].assets.single().state)
        assertEquals(0, uploadsOf(fresh, "a.log"))

        val stale = FakeGitHub().apply {
            release("recordings", Asset(1, "a.log", 4, "starter", digest = null, updatedAt = NOW - RecordingUpload.STALE_ASSET_MS - 1))
        }
        val staleFiles = FakeFiles(file("a.log"))
        val replaced = uploader(stale, staleFiles).run(emptySet())
        assertNull(replaced.problem)
        assertEquals(listOf("a.log"), replaced.deleted)
        assertEquals("uploaded", stale.releases[0].assets.single().state)
        assertEquals(digestFor(10), stale.releases[0].assets.single().digest)
    }

    @Test
    fun busyIsCheckedBeforeUploadAndDelete() {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("keep.log"), file("skip.log"))
        val busy = HashSet<String>()
        files.afterRead = { name ->
            if (name == "keep.log") { busy += "keep.log"; busy += "skip.log" }
        }
        val r = uploader(gh, files).run(busy = { busy.toSet() })
        assertEquals(listOf("keep.log"), files.opened)
        assertEquals(0, files.deleteCalls)
        assertEquals(listOf("keep.log", "skip.log"), files.files.map { it.name }.sorted())
        assertTrue(gh.releases[0].assets.isEmpty())
        assertEquals(listOf("keep.log (busy)", "skip.log (busy)"), r.skipped.sorted())
        assertTrue(r.retry)
    }

    @Test
    fun aPublicRepoOrAMissingOneRefusesTheUpload() {
        val pub = FakeGitHub().apply { release("recordings"); repoPrivate = false }
        val pubFiles = FakeFiles(file("a.log"))
        val refused = uploader(pub, pubFiles).run(emptySet())
        assertFalse(refused.retry)
        assertTrue(refused.problem!!.contains("public"))
        assertEquals(1, pubFiles.files.size)
        assertTrue(pub.calls.none { it.startsWith("POST https://uploads") })
        assertTrue(pub.calls.none { it.contains("/releases") })

        for (code in listOf(404, 403)) {
            val gh = FakeGitHub().apply { release("recordings"); repoCode = code }
            val files = FakeFiles(file("a.log"))
            val r = uploader(gh, files).run(emptySet())
            assertFalse(r.retry)
            val why = r.problem.orEmpty()
            assertTrue(why.contains("token"))
            assertTrue(why.contains(code.toString()))
            assertEquals(1, files.files.size)
            assertTrue(gh.calls.none { it.startsWith("POST https://uploads") })
        }
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        fun bytesFor(size: Int) = ByteArray(size) { ((it * 31) + 7).toByte() }
        fun digestFor(size: Int) = "sha256:" + hashStream(bytesFor(size).inputStream()).first
    }

    /** Runs one pass only when [route] allows it, on the fakes above. */
    private fun pass(route: UploadRoute.Choice): Pair<FakeGitHub, FakeFiles> {
        val gh = FakeGitHub().apply { release("recordings") }
        val files = FakeFiles(file("drive.log.zst"))
        if (route.uploads) uploader(gh, files).run(emptySet())
        return gh to files
    }

    @Test
    fun cellularOnlyUploadsTheFileWhenAllowed() {
        val cell = UploadRoute.Network(id = 1, cellular = true, internet = true, validated = true)
        val route = UploadRoute.choose(allowCellular = true, networks = listOf(cell), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.JOB, route.bind)
        val (gh, files) = pass(route)
        assertTrue(gh.calls.any { it.startsWith("POST https://uploads.github.com/") })
        assertTrue(files.files.isEmpty())
    }

    @Test
    fun bothNetworksUploadOnTheWifiChoice() {
        val cell = UploadRoute.Network(id = 1, cellular = true, internet = true, validated = true)
        val wifi = UploadRoute.Network(id = 2, wifi = true, internet = true, validated = true, unmetered = true)
        val route = UploadRoute.choose(true, listOf(cell, wifi), jobNetworkId = 1)
        assertEquals(2L, route.networkId)
        val (gh, files) = pass(route)
        assertTrue(gh.calls.any { it.startsWith("POST https://uploads.github.com/") })
        assertTrue(files.files.isEmpty())
    }

    @Test
    fun cellularOnlyDoesNotUploadWhenDisallowed() {
        val cell = UploadRoute.Network(id = 1, cellular = true, internet = true, validated = true)
        val route = UploadRoute.choose(allowCellular = false, networks = listOf(cell), jobNetworkId = 1)
        assertFalse(route.uploads)
        val (gh, files) = pass(route)
        assertEquals(emptyList<String>(), gh.calls)
        assertEquals(listOf("drive.log.zst"), files.files.map { it.name })
    }

    @Test
    fun theDefaultRouteDoesNotUploadCellular() {
        assertFalse(UploadRoute.ALLOW_CELLULAR_DEFAULT)
        val cell = UploadRoute.Network(id = 1, cellular = true, internet = true, validated = true)
        val route = UploadRoute.choose(UploadRoute.ALLOW_CELLULAR_DEFAULT, listOf(cell), 1)
        val (gh, files) = pass(route)
        assertEquals(emptyList<String>(), gh.calls)
        assertEquals(1, files.files.size)
    }
}

class CopyExactlyTest {
    @Test
    fun cutsAGrownFile() {
        val data = ByteArray(100_000) { it.toByte() }
        val out = java.io.ByteArrayOutputStream()
        val hash = copyExactly(data.inputStream(), out, 70_000)
        assertEquals(70_000, out.size())
        assertEquals(hashStream(data.copyOf(70_000).inputStream()).first, hash)
    }

    @Test(expected = java.io.IOException::class)
    fun failsOnAShrunkFile() {
        copyExactly(ByteArray(10).inputStream(), java.io.ByteArrayOutputStream(), 11)
    }
}
