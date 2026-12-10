package com.ehoeve.canlens.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant

/**
 * Uploading finished recordings to a GitHub release, then deleting the phone's copy once GitHub holds the same bytes.
 * The same REST calls as the owner's Termux script (`gh release view` / `gh release upload`): list a release's
 * assets, `POST uploads.github.com/.../assets?name=`, and a release made when the current one is nearly full.
 */
object RecordingUpload {
    /** The repository the owner keeps recordings in (private). */
    const val DEFAULT_REPO = "ehoeve786/canlens-logs"
    const val FIRST_TAG = "recordings"
    /** GitHub takes at most 1,000 assets per release; a new one starts this many short of that. */
    const val RELEASE_LIMIT = 1000
    const val RELEASE_SPARE = 10
    /** A file GitHub rejects with a 422 that is not a duplicate is tried this many times, then left. */
    const val FILE_ATTEMPTS = 3
    /** A non-uploaded asset newer than this may be another uploader's; it is left alone this pass. */
    const val STALE_ASSET_MS = 30L * 60 * 1000

    /** Folders under `Download/CANLens/` whose files go; `comma-rlogs/` is the comma's raw logs, left out (owner's choice). */
    val FOLDERS = listOf("comma", "dashkit", "merged")
    val ENDINGS = listOf(".zst", ".csv", ".log", ".zip")
    /** Names GitHub keeps as they are: anything else it renames, and the check after the upload would never match. */
    // GitHub also renames a leading or trailing dot, so the name must start and end with a letter or digit
    private val SAFE_NAME = Regex("[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?")
    private val TAG = Regex("recordings(-\\d{4}-\\d{2}(-[b-z])?)?")
    private val REPO = Regex("[A-Za-z0-9-]+/[A-Za-z0-9._-]+")

    /** `owner/name`; `.` and `..` are not repository names and would change the API path. */
    fun validRepo(repo: String) = REPO.matches(repo) && repo.substringAfter('/').let { it != "." && it != ".." }

    /**
     * Whether a file at [relativePath] (MediaStore's `Download/CANLens/comma/<recording>/`, with or without the
     * trailing slash) named [name] is one to upload. Empty files are not: GitHub refuses them.
     */
    fun wanted(relativePath: String, name: String, size: Long): Boolean {
        val parts = relativePath.trim('/').split('/')
        if (parts.size < 3 || !parts[0].equals("Download", ignoreCase = true) || parts[1] != "CANLens") return false
        if (parts[2] !in FOLDERS) return false
        return size > 0 && ENDINGS.any { name.endsWith(it) } && SAFE_NAME.matches(name)
    }

    fun isRecordingsTag(tag: String) = TAG.matches(tag)

    /** `recordings` first, then by month and letter: the last one is the one being filled. */
    fun ordered(tags: Collection<String>): List<String> = tags.filter(::isRecordingsTag).sortedBy { it.removePrefix(FIRST_TAG) }

    /** The tag of the release after a full one: `recordings-2026-12`, then `-b`, `-c`, … in the same month. */
    fun nextTag(existing: Collection<String>, year: Int, month: Int): String {
        val base = "$FIRST_TAG-%04d-%02d".format(year, month)
        if (base !in existing) return base
        for (letter in 'b'..'z') "$base-$letter".let { if (it !in existing) return it }
        throw IOException("every recordings release of $base is in use")
    }

    fun hasRoom(assets: Int) = assets < RELEASE_LIMIT - RELEASE_SPARE

    /**
     * Checked upload: GitHub holds these bytes under this name. [sha256] is the lowercase hex of the bytes sent.
     * A missing or different `digest` is not a match: the phone's copy stays.
     */
    fun verified(asset: Asset, name: String, size: Long, sha256: String) =
        asset.name == name && asset.size == size && asset.state == "uploaded" && digestMatches(asset.digest, sha256)

    /** GitHub's `digest` is `sha256:<hex>`. Blank or any other form does not match. */
    fun digestMatches(header: String?, sha256: String): Boolean {
        val hex = digestHex(header) ?: return false
        return sha256.isNotEmpty() && hex.equals(sha256, ignoreCase = true)
    }

    /** The hex of a `sha256:` digest, lowercased, or null when [header] is not one. */
    fun digestHex(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val mark = "sha256:"
        if (!header.startsWith(mark, ignoreCase = true)) return null
        val hex = header.substring(mark.length)
        if (hex.isEmpty()) return null
        return hex.lowercase()
    }

    /** Settings text for files a pass left unfinished. Each entry is `name (reason)`. */
    fun skippedStatus(skipped: List<String>) =
        "left ${skipped.size} for the next pass: ${skipped.take(3).joinToString()}"

    /** True when a non-uploaded asset is older than [STALE_ASSET_MS], so no uploader is still sending it. */
    fun stale(asset: Asset, now: Long): Boolean {
        val at = asset.updatedAt ?: return false
        return now - at > STALE_ASSET_MS
    }

    /**
     * Where a recording starts its next file, in MiB compressed: 25 fits the upload limits of AI chats, 100 (the default)
     * is about 16 min of a comma drive; 0 is GitHub's per-file limit, so in practice what the phone can load decides.
     */
    val SPLIT_CHOICES = listOf(25, 100, 0)
    const val DEFAULT_SPLIT_MIB = 100
    /** Under GitHub's 2 GiB per asset, with room for the batch that ends a file. */
    const val GITHUB_FILE_MIB = 2000

    fun splitBytes(mib: Int): Long = (if (mib in SPLIT_CHOICES && mib > 0) mib else if (mib == 0) GITHUB_FILE_MIB else DEFAULT_SPLIT_MIB) * 1024L * 1024L

    fun uploadUrl(repo: String, releaseId: Long, name: String) =
        "https://uploads.github.com/repos/$repo/releases/$releaseId/assets?name=" + URLEncoder.encode(name, "UTF-8")
}

data class Release(val id: Long, val tag: String)

data class Asset(
    val id: Long,
    val name: String,
    val size: Long,
    val state: String,
    /** GitHub's `digest` (`sha256:<hex>`), or null when the reply has none. */
    val digest: String? = null,
    /** `updated_at` in epoch milliseconds, or null when the reply has none. */
    val updatedAt: Long? = null,
)

/**
 * Size and the MediaStore markers captured together.
 * [sameContent] is what an upload compares. [modified] (`DATE_MODIFIED`) and [generation]
 * (`GENERATION_MODIFIED`) are kept so a log can show them, and are not a content change: MediaStore
 * bumps both when it rescans an item. Publishing a recording clears the date and size to force that
 * scan, and opening the file can start another. The bytes and the size from `fstat` stay put, so a
 * stamp that required the date and generation to match the listing never matched again: every pass
 * uploaded, then deleted the new asset, and the phone copy stayed.
 */
data class FileStamp(val size: Long, val modified: Long, val generation: Long, val pending: Boolean = false) {
    /** The bytes are still the listed ones: same size, and not put back to pending. Date and generation are ignored. */
    fun sameContent(other: FileStamp) = size == other.size && pending == other.pending
}

/** A file waiting on the phone. [key] is how the phone finds it again (a MediaStore id). */
data class LocalFile(
    val key: String,
    val relativePath: String,
    val name: String,
    val size: Long,
    /** MediaStore `DATE_MODIFIED` (seconds). 0 when the listing has none. */
    val modified: Long = 0,
    /** MediaStore `GENERATION_MODIFIED`. 0 on Android 10, which has no such column. */
    val generation: Long = 0,
    /** MediaStore `IS_PENDING`: the recorder still has it open. Not uploaded. */
    val pending: Boolean = false,
) {
    fun stamp() = FileStamp(size, modified, generation, pending)
}

/** The phone's side: what is there, reading one, deleting one. */
interface UploadFiles {
    fun list(): List<LocalFile>
    fun open(file: LocalFile): InputStream
    /** False when the phone wouldn't let it go (a file of another app without All files access). */
    fun delete(file: LocalFile): Boolean
    /** The file's size and change markers now, or null when it is gone. */
    fun stat(file: LocalFile): FileStamp?
}

/** How many times a file has been rejected by GitHub. The phone keeps this across passes. */
interface AttemptLog {
    fun count(name: String): Int
    fun increment(name: String): Int
    fun clear(name: String)
}

class MemoryAttempts : AttemptLog {
    private val n = HashMap<String, Int>()
    override fun count(name: String) = n[name] ?: 0
    override fun increment(name: String): Int = (count(name) + 1).also { n[name] = it }
    override fun clear(name: String) { n.remove(name) }
}

class HttpReply(val code: Int, val body: String)

/** One HTTP exchange. [body], when given, writes exactly [length] bytes. */
fun interface Http {
    fun send(method: String, url: String, headers: Map<String, String>, length: Long, body: ((OutputStream) -> Unit)?): HttpReply
}

/** [Http] over [HttpURLConnection]; [connect] opens it (on Android, on the Wi-Fi network the job was given). */
class UrlHttp(private val connect: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }) : Http {
    @Volatile private var current: HttpURLConnection? = null

    /** Ends the exchange under way, if any: its call throws. */
    fun abort() { current?.disconnect() }

    override fun send(method: String, url: String, headers: Map<String, String>, length: Long, body: ((OutputStream) -> Unit)?): HttpReply {
        val c = connect(URL(url))
        current = c
        try {
            c.requestMethod = method
            c.connectTimeout = 20_000
            c.readTimeout = 120_000
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                // streamed, not held in memory
                c.setFixedLengthStreamingMode(length)
                c.outputStream.use(body)
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.use { readCapped(it).toString(Charsets.UTF_8) }.orEmpty()
            return HttpReply(code, text)
        } finally {
            c.disconnect()
            current = null
        }
    }
}

/** The largest API reply read; a page of 100 assets is about 100 KB. A bigger one fails the exchange (an IOException: retried later). */
const val MAX_REPLY_BYTES = 8 shl 20

/** All of [input], or an IOException once it passes [cap] bytes, so a runaway reply can't fill the heap. */
fun readCapped(input: InputStream, cap: Int = MAX_REPLY_BYTES): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > cap) throw IOException("reply over ${cap shr 20} MiB")
        out.write(buffer, 0, n)
    }
}

/** Sends exactly [size] bytes and returns their sha256 (lowercase hex). A file that grew is cut there; one that shrank fails. */
fun copyExactly(input: InputStream, out: OutputStream, size: Long, sent: (Long) -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(COPY_BUFFER)
    var left = size
    var told = 0L
    while (left > 0) {
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (n < 0) throw IOException("file shorter than its listed $size bytes")
        digest.update(buffer, 0, n)
        out.write(buffer, 0, n)
        left -= n
        // every 256 KiB and at the end: often enough for a bar, not a call per buffer
        if (size - left - told >= PROGRESS_STEP || left == 0L) { told = size - left; sent(told) }
    }
    return hex(digest.digest())
}

/** The whole stream, once: lowercase sha256 hex and how many bytes that was. */
fun hashStream(input: InputStream): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(COPY_BUFFER)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
        total += n
    }
    return hex(digest.digest()) to total
}

/** Lowercase hex of [bytes], without a String per byte. */
internal fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val b = bytes[i].toInt() and 0xff
        out[i * 2] = digits[b ushr 4]
        out[i * 2 + 1] = digits[b and 0xf]
    }
    return String(out)
}

private const val COPY_BUFFER = 1 shl 16
private const val PROGRESS_STEP = 256L * 1024

/** A reply that says what to do next: [retry] later (network, GitHub busy), or not until something changes (token). */
class UploadProblem(message: String, val retry: Boolean) : IOException(message)

/** GitHub refused this one file (a 422 that is not a duplicate). The pass goes on to the next file. */
class FileRejected(message: String) : IOException(message)

/** The REST calls on [repo]'s releases. */
class GitHubReleases(private val repo: String, private val token: String, private val http: Http) {
    private fun headers(extra: Map<String, String> = emptyMap()) = mapOf(
        "Authorization" to "Bearer $token",
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28",
        "User-Agent" to "CANLens",
    ) + extra

    private fun call(method: String, path: String, body: String? = null): HttpReply {
        val bytes = body?.toByteArray(Charsets.UTF_8)
        val reply = http.send(method, "https://api.github.com/repos/$repo$path",
            headers(if (bytes != null) mapOf("Content-Type" to "application/json") else emptyMap()),
            bytes?.size?.toLong() ?: -1, bytes?.let { b -> { out: OutputStream -> out.write(b) } })
        return reply
    }

    /** A rate limit is a 429, or a 403 whose message says so; any other 403 is the token's rights. */
    private fun rateLimited(code: Int, why: String) = code == 429 || why.contains("rate limit", ignoreCase = true)

    private fun fail(what: String, reply: HttpReply): Nothing {
        val why = Naming.httpError(reply.body, reply.code)
        throw when (reply.code) {
            401 -> UploadProblem("GitHub refused the token ($why)", retry = false)
            403, 429 -> if (rateLimited(reply.code, why)) UploadProblem("$what: $why", retry = true)
                else UploadProblem("The token may not $what in $repo ($why)", retry = false)
            404 -> UploadProblem("$repo not found, or the token can't see it ($why)", retry = false)
            else -> UploadProblem("$what: $why", retry = reply.code >= 500 || reply.code == 408)
        }
    }

    /**
     * Once per pass, before anything is sent: recordings go only to a private repository.
     * A 404 or a 403 (other than a rate limit) is the token's scope.
     */
    fun requirePrivate() {
        val reply = call("GET", "")
        when (reply.code) {
            200 -> {
                val priv = Json.parse(reply.body).asObj?.get("private")?.asBool
                if (priv != true) throw UploadProblem("$repo is public. Recordings go only to a private repository.", retry = false)
            }
            404 -> throw UploadProblem(tokenScope("404"), retry = false)
            403 -> {
                val why = Naming.httpError(reply.body, 403)
                if (rateLimited(403, why)) throw UploadProblem("see $repo: $why", retry = true)
                throw UploadProblem(tokenScope("403"), retry = false)
            }
            else -> fail("see $repo", reply)
        }
    }

    private fun tokenScope(code: String) =
        "The token can't see $repo ($code). Use a fine-grained token for only that repository, with Contents: Read and write."

    private fun pages(path: String, what: String): List<Json> {
        val all = ArrayList<Json>()
        for (page in 1..MAX_PAGES) {
            val reply = call("GET", "$path${if ('?' in path) '&' else '?'}per_page=100&page=$page")
            if (reply.code != 200) fail(what, reply)
            val items = Json.parse(reply.body).asArr ?: throw UploadProblem("$what: not a list", retry = true)
            all += items
            if (items.size < 100) break
        }
        return all
    }

    fun releases(): List<Release> = pages("/releases", "list releases").mapNotNull(::release)

    fun assets(release: Release): List<Asset> = pages("/releases/${release.id}/assets", "list assets").mapNotNull(::asset)

    fun asset(id: Long): Asset? {
        val reply = call("GET", "/releases/assets/$id")
        if (reply.code == 404) return null
        if (reply.code != 200) fail("check an asset", reply)
        return asset(Json.parse(reply.body))
    }

    fun deleteAsset(id: Long) {
        val reply = call("DELETE", "/releases/assets/$id")
        if (reply.code != 204 && reply.code != 404) fail("delete an asset", reply)
    }

    /** Null when [tag] exists already (made meanwhile by the Termux script): list again. */
    fun createRelease(tag: String): Release? {
        val reply = call("POST", "/releases", Json.obj(
            "tag_name" to Json.str(tag),
            "name" to Json.str(tag),
            "body" to Json.str("CANLens recordings, uploaded by the app."),
            "make_latest" to Json.str("false"),
        ))
        if (reply.code == 422) return null
        if (reply.code != 201) fail("make release $tag", reply)
        return release(Json.parse(reply.body)) ?: throw UploadProblem("make release $tag: unreadable reply", retry = true)
    }

    /**
     * The new asset, or null when the name is taken (`errors[].code` of `already_exists` only).
     * Any other 422 rejects this file and does not stop the pass.
     */
    fun upload(release: Release, name: String, size: Long, write: (OutputStream) -> Unit): Asset? {
        val reply = http.send("POST", RecordingUpload.uploadUrl(repo, release.id, name),
            headers(mapOf("Content-Type" to "application/octet-stream")), size, write)
        if (reply.code == 422) {
            if (alreadyExists(reply.body)) return null
            throw FileRejected("$name: ${Naming.httpError(reply.body, 422)}")
        }
        if (reply.code != 201) fail("upload $name", reply)
        return asset(Json.parse(reply.body))
    }

    /** A duplicate name, and nothing else. A body that does not parse is not one. */
    internal fun alreadyExists(body: String): Boolean = runCatching {
        Json.parse(body).asObj?.get("errors")?.asArr.orEmpty().any { it.asObj?.get("code")?.asStr == "already_exists" }
    }.getOrDefault(false)

    private fun release(j: Json): Release? {
        val o = j.asObj ?: return null
        val id = (o["id"] as? Json.Num)?.value?.toLong() ?: return null
        return Release(id, o["tag_name"]?.asStr ?: return null)
    }

    private fun asset(j: Json): Asset? {
        val o = j.asObj ?: return null
        return Asset(
            (o["id"] as? Json.Num)?.value?.toLong() ?: return null,
            o["name"]?.asStr ?: return null,
            (o["size"] as? Json.Num)?.value?.toLong() ?: return null,
            o["state"]?.asStr.orEmpty(),
            o["digest"]?.asStr?.takeIf { it.isNotBlank() },
            o["updated_at"]?.asStr?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() },
        )
    }

    private companion object { const val MAX_PAGES = 20 }
}

/** Where a pass is, for a progress bar: the file being sent ([sent] of [total] bytes), and the queue. */
data class UploadProgress(
    val step: String,
    val file: String? = null,
    val sent: Long = 0,
    val total: Long = 0,
    /** Files of this pass: finished (uploaded or found uploaded), still to go, and left (conflicts, failed). */
    val done: Int = 0,
    val waiting: Int = 0,
    val failed: List<String> = emptyList(),
) {
    val fraction: Float get() = if (total > 0) (sent.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
}

/** What one pass did. [problem] set: it stopped there; [retry] says whether trying again later may help. */
data class UploadResult(
    val uploaded: List<String>,
    val deleted: List<String>,
    /** Uploaded (or found uploaded) but the phone kept the file. */
    val kept: List<String>,
    /** On GitHub under the same name with another size, or a digest that is missing or different. */
    val conflicts: List<String>,
    val problem: String? = null,
    val retry: Boolean = false,
    val stopped: Boolean = false,
    /** Rejected by GitHub (a 422 that is not a duplicate), including files past [RecordingUpload.FILE_ATTEMPTS]. */
    val failed: List<String> = emptyList(),
    /** Left for the next pass, each `name (reason)`: busy, changed while checking, upload in progress on GitHub, name taken but not found, not verified. */
    val skipped: List<String> = emptyList(),
)

/**
 * One pass over the finished files. The phone's copy is deleted only when a fresh read hashes to the sha256 GitHub
 * holds and the file is still the listed size and not pending. Date modified and generation are not compared: a
 * MediaStore rescan bumps them while the bytes stay. A file that is busy, pending, or a different size is left, and
 * an asset this pass just created is removed so the next pass can send it whole. [busy] is read again before each
 * upload and each delete.
 */
class RecordingUploader(
    private val github: GitHubReleases,
    private val files: UploadFiles,
    /** Year and month for a new release's tag. */
    private val month: () -> Pair<Int, Int>,
    private val attempts: AttemptLog = MemoryAttempts(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun run(busy: Set<String>, stop: () -> Boolean = { false }, onProgress: (UploadProgress) -> Unit = {}): UploadResult =
        run({ busy }, stop, onProgress)

    fun run(busy: () -> Set<String>, stop: () -> Boolean = { false }, onProgress: (UploadProgress) -> Unit = {}): UploadResult {
        val uploaded = ArrayList<String>()
        val deleted = ArrayList<String>()
        val kept = ArrayList<String>()
        val conflicts = ArrayList<String>()
        val failedNames = ArrayList<String>()
        val skipped = ArrayList<String>()
        var finished = 0
        var total = 0
        var retryLater = false
        var current: String? = null
        val held = HashMap<String, Asset>()

        fun waitingLeft() = (total - finished - conflicts.size - failedNames.size).coerceAtLeast(0)
        fun shownFailed() = (conflicts + failedNames).distinct()
        fun progress(step: String, file: String? = null, sent: Long = 0, size: Long = 0) =
            onProgress(UploadProgress(step, file, sent, size, finished, waitingLeft(), shownFailed()))
        fun result(problem: String? = null, retry: Boolean = false, stopped: Boolean = false): UploadResult {
            val again = if (problem != null || stopped) retry else retry || retryLater
            if (problem != null) onProgress(UploadProgress(problem, null, 0, 0, finished, waitingLeft(), (shownFailed() + listOfNotNull(current)).distinct()))
            return UploadResult(uploaded, deleted, kept, conflicts, problem, again, stopped, failedNames.toList(), skipped.toList())
        }
        fun later(name: String, reason: String) { skipped += "$name ($reason)"; retryLater = true }
        /**
         * Why [file] must not be uploaded or deleted, or null when its bytes are still the listed ones.
         * Busy and pending mean the recorder still has it. A different size (or a file that vanished) means it
         * changed. Date and generation are not a reason.
         */
        fun changing(file: LocalFile): String? {
            if (file.name in busy()) return "busy"
            val now = files.stat(file) ?: return "changed while checking"
            if (now.pending) return "busy"
            if (!now.sameContent(file.stamp())) return "changed while checking"
            return null
        }

        try {
            val open = busy()
            val waiting = files.list().filter {
                !it.pending && it.name !in open && RecordingUpload.wanted(it.relativePath, it.name, it.size)
            }.sortedBy { it.relativePath + it.name }
            total = waiting.size
            if (waiting.isEmpty()) return result()
            progress("Looking at the releases")
            github.requirePrivate()
            var releases = github.releases().filter { RecordingUpload.isRecordingsTag(it.tag) }
            var release: Release? = null
            var count = 0
            fun load() {
                held.clear()
                val byTag = releases.associateBy { it.tag }
                for (tag in RecordingUpload.ordered(byTag.keys)) {
                    val assets = github.assets(byTag.getValue(tag))
                    for (a in assets) held[a.name] = a
                    release = byTag.getValue(tag); count = assets.size
                }
            }
            load()

            fun lookup(into: Release, name: String): Asset? =
                github.assets(into).firstOrNull { it.name == name }?.let { github.asset(it.id) ?: it }

            /** Removes an asset this pass created, so a later pass can send the whole file. */
            fun dropOwn(file: LocalFile, ownAsset: Asset?) {
                if (ownAsset == null) return
                github.deleteAsset(ownAsset.id)
                held.remove(file.name)
            }

            /**
             * Deletes the phone's copy once [sha] (lowercase hex) is still what a fresh read hashes to.
             * [ownAsset] is one this pass just created: it is removed when the bytes moved, so the next pass can send it whole.
             * An asset that was already on GitHub is left in place when the bytes differ (a conflict).
             */
            fun finishDelete(file: LocalFile, ownAsset: Asset?, sha: String): Boolean {
                fun abandon(reason: String): Boolean {
                    dropOwn(file, ownAsset)
                    later(file.name, reason)
                    return false
                }
                changing(file)?.let { return abandon(it) }
                val (hex, n) = files.open(file).use { hashStream(it) }
                if (n != file.size || !hex.equals(sha, ignoreCase = true)) {
                    if (ownAsset != null) return abandon("changed while checking")
                    conflicts += file.name
                    return false
                }
                // the read itself can be what a scanner notices; only a new size or a pending flag stops the delete
                changing(file)?.let { return abandon(it) }
                val gone = files.delete(file)
                if (!gone) changing(file)?.let { return abandon(it) }
                if (gone) deleted += file.name else kept += file.name
                finished++
                attempts.clear(file.name)
                return true
            }

            /** A name GitHub already has as `uploaded`: delete the phone's copy only when the sha256 matches. */
            fun settleUploaded(file: LocalFile, asset: Asset) {
                changing(file)?.let { later(file.name, it); return }
                val sha = RecordingUpload.digestHex(asset.digest)
                if (asset.size != file.size || sha == null) { conflicts += file.name; return }
                finishDelete(file, null, sha)
            }

            for (file in waiting) {
                if (stop()) return result(stopped = true)
                current = file.name
                if (attempts.count(file.name) >= RecordingUpload.FILE_ATTEMPTS) { failedNames += file.name; continue }
                // again, in case the recorder opened it while an earlier file was going
                val why = changing(file)
                if (why != null) { later(file.name, why); continue }
                val old = held[file.name]
                if (old != null && old.state == "uploaded") { settleUploaded(file, old); continue }
                // a cut-off upload leaves an asset that isn't "uploaded"; a fresh one may still be in flight
                if (old != null) {
                    if (!RecordingUpload.stale(old, now())) { later(file.name, "upload in progress on GitHub"); continue }
                    github.deleteAsset(old.id)
                    held.remove(file.name)
                }
                if (release == null || !RecordingUpload.hasRoom(count)) {
                    val (year, month) = month()
                    val tag = RecordingUpload.nextTag(releases.map { it.tag }, year, month)
                    progress("Making release $tag")
                    val made = github.createRelease(tag)
                    if (made == null) { releases = github.releases().filter { RecordingUpload.isRecordingsTag(it.tag) }; load() }
                    else { releases = releases + made; release = made; count = 0 }
                }
                val into = release?.takeIf { RecordingUpload.hasRoom(count) } ?: return result("No recordings release with room", retry = true)
                val step = "Uploading ${file.name}"
                progress(step, file.name, 0, file.size)
                var sha = ""
                fun post(): Asset? = github.upload(into, file.name, file.size) { out ->
                    files.open(file).use { sha = copyExactly(it, out, file.size) { n -> progress(step, file.name, n, file.size) } }
                }
                /** GitHub refused the file itself: counted, and tried again on a later pass until [RecordingUpload.FILE_ATTEMPTS]. */
                fun rejected() {
                    failedNames += file.name
                    if (attempts.increment(file.name) < RecordingUpload.FILE_ATTEMPTS) retryLater = true
                }
                var created = try {
                    post()
                } catch (e: FileRejected) { rejected(); continue }
                if (created == null) {
                    val existing = lookup(into, file.name)
                    when {
                        existing == null -> { later(file.name, "name taken but not found"); continue }
                        existing.state == "uploaded" -> { held[file.name] = existing; count++; settleUploaded(file, existing); continue }
                        !RecordingUpload.stale(existing, now()) -> { held[file.name] = existing; count++; later(file.name, "upload in progress on GitHub"); continue }
                        else -> {
                            github.deleteAsset(existing.id)
                            created = try {
                                post()
                            } catch (e: FileRejected) { rejected(); continue }
                            if (created == null) { later(file.name, "name taken but not found"); continue }
                        }
                    }
                }
                count++
                // checked against GitHub's own record, read again, not the upload's reply alone
                val asset = github.asset(created.id) ?: created
                if (!RecordingUpload.verified(asset, file.name, file.size, sha)) {
                    held[file.name] = asset
                    if (asset.state == "uploaded") conflicts += file.name else later(file.name, "not verified")
                    continue
                }
                held[file.name] = asset
                if (finishDelete(file, asset, sha)) { uploaded += file.name; progress("Uploaded ${file.name}") } else count--
            }
            current = null
            progress("Done")
            return result()
        } catch (e: UploadProblem) {
            return result(e.message, e.retry)
        } catch (e: IOException) {
            return result(if (stop()) null else e.message ?: e.javaClass.simpleName, retry = true, stopped = stop())
        }
    }
}
