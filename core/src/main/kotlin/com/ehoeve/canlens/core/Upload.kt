package com.ehoeve.canlens.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Uploading finished recordings to a GitHub release, then deleting the phone's copy once GitHub holds it whole.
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

    /** Folders under `Download/CANLens/` whose files go; `comma-rlogs/` is the comma's raw logs, left out (owner's choice). */
    val FOLDERS = listOf("comma", "dashkit", "merged")
    val ENDINGS = listOf(".zst", ".csv", ".log", ".zip")
    /** Names GitHub keeps as they are: anything else it renames, and the check after the upload would never match. */
    private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")
    private val TAG = Regex("recordings(-\\d{4}-\\d{2}(-[b-z])?)?")
    private val REPO = Regex("[A-Za-z0-9-]+/[A-Za-z0-9._-]+")

    fun validRepo(repo: String) = REPO.matches(repo)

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

    /** Checked upload: GitHub holds the file whole under its own name. Only then may the phone's copy go. */
    fun verified(asset: Asset, name: String, size: Long) = asset.name == name && asset.size == size && asset.state == "uploaded"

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

data class Asset(val id: Long, val name: String, val size: Long, val state: String)
data class Release(val id: Long, val tag: String)

/** A file waiting on the phone. [key] is how the phone finds it again (a MediaStore id). */
data class LocalFile(val key: String, val relativePath: String, val name: String, val size: Long)

/** The phone's side: what is there, reading one, deleting one. */
interface UploadFiles {
    fun list(): List<LocalFile>
    fun open(file: LocalFile): InputStream
    /** False when the phone wouldn't let it go (a file of another app without All files access). */
    fun delete(file: LocalFile): Boolean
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
            val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return HttpReply(code, text)
        } finally {
            c.disconnect()
            current = null
        }
    }
}

/** Sends exactly [size] bytes: a file that grew since it was listed is cut there, one that shrank fails the upload. */
fun copyExactly(input: InputStream, out: OutputStream, size: Long, sent: (Long) -> Unit = {}) {
    val buffer = ByteArray(1 shl 16)
    var left = size
    var told = 0L
    while (left > 0) {
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (n < 0) throw IOException("file shorter than its listed $size bytes")
        out.write(buffer, 0, n)
        left -= n
        // every 256 KiB and at the end: often enough for a bar, not a call per buffer
        if (size - left - told >= PROGRESS_STEP || left == 0L) { told = size - left; sent(told) }
    }
}

private const val PROGRESS_STEP = 256L * 1024

/** A reply that says what to do next: [retry] later (network, GitHub busy), or not until something changes (token). */
class UploadProblem(message: String, val retry: Boolean) : IOException(message)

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

    private fun fail(what: String, reply: HttpReply): Nothing {
        val why = Naming.httpError(reply.body, reply.code)
        throw when (reply.code) {
            401 -> UploadProblem("GitHub refused the token ($why)", retry = false)
            // a rate limit is a 403 or 429 with a message saying so; any other 403 is the token's rights
            403, 429 -> if (reply.code == 429 || why.contains("rate limit", ignoreCase = true)) UploadProblem("$what: $why", retry = true)
                else UploadProblem("The token may not $what in $repo ($why)", retry = false)
            404 -> UploadProblem("$repo not found, or the token can't see it ($why)", retry = false)
            else -> UploadProblem("$what: $why", retry = reply.code >= 500 || reply.code == 408)
        }
    }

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

    /** Null when an asset of that name is there already (422): the caller looks again. */
    fun upload(release: Release, name: String, size: Long, write: (OutputStream) -> Unit): Asset? {
        val reply = http.send("POST", RecordingUpload.uploadUrl(repo, release.id, name),
            headers(mapOf("Content-Type" to "application/octet-stream")), size, write)
        if (reply.code == 422) return null
        if (reply.code != 201) fail("upload $name", reply)
        return asset(Json.parse(reply.body))
    }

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
    /** On GitHub under the same name with another size: left alone for the owner. */
    val conflicts: List<String>,
    val problem: String? = null,
    val retry: Boolean = false,
    val stopped: Boolean = false,
)

/**
 * One pass: every wanted file not in [busy] (being written) is uploaded to the release being filled, checked
 * ([RecordingUpload.verified] on a fresh read of the asset) and then deleted from the phone. A file GitHub already
 * holds whole (the Termux script took it) is only deleted. Stops at the first error that isn't the file's own.
 */
class RecordingUploader(
    private val github: GitHubReleases,
    private val files: UploadFiles,
    /** Year and month for a new release's tag. */
    private val month: () -> Pair<Int, Int>,
) {
    fun run(busy: Set<String>, stop: () -> Boolean = { false }, onProgress: (UploadProgress) -> Unit = {}): UploadResult {
        val uploaded = ArrayList<String>(); val deleted = ArrayList<String>(); val kept = ArrayList<String>(); val conflicts = ArrayList<String>()
        var finished = 0
        var total = 0
        var current: String? = null
        fun progress(step: String, file: String? = null, sent: Long = 0, size: Long = 0) =
            onProgress(UploadProgress(step, file, sent, size, finished, total - finished - conflicts.size, conflicts.toList()))
        fun result(problem: String? = null, retry: Boolean = false, stopped: Boolean = false): UploadResult {
            if (problem != null) onProgress(UploadProgress(problem, null, 0, 0, finished, total - finished - conflicts.size, conflicts + listOfNotNull(current)))
            return UploadResult(uploaded, deleted, kept, conflicts, problem, retry, stopped)
        }
        try {
            val waiting = files.list().filter { it.name !in busy && RecordingUpload.wanted(it.relativePath, it.name, it.size) }.sortedBy { it.relativePath + it.name }
            total = waiting.size
            if (waiting.isEmpty()) return result()
            progress("Looking at the releases")
            var releases = github.releases().filter { RecordingUpload.isRecordingsTag(it.tag) }
            // what every recordings release holds, by name, so nothing is sent twice
            val held = HashMap<String, Asset>()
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
            for (file in waiting) {
                if (stop()) return result(stopped = true)
                current = file.name
                val old = held[file.name]
                if (old != null && old.state == "uploaded") {
                    if (old.size == file.size) { if (files.delete(file)) deleted += file.name else kept += file.name; finished++ }
                    else conflicts += file.name
                    continue
                }
                // a cut-off upload leaves an asset that isn't "uploaded": it goes, and the file is sent again
                if (old != null) { github.deleteAsset(old.id); held.remove(file.name) }
                if (release == null || !RecordingUpload.hasRoom(count)) {
                    val (year, month) = month()
                    val tag = RecordingUpload.nextTag(releases.map { it.tag }, year, month)
                    progress("Making release $tag")
                    val made = github.createRelease(tag)
                    if (made == null) { releases = github.releases().filter { RecordingUpload.isRecordingsTag(it.tag) }; load() }
                    else { releases = releases + made; release = made; count = 0 }
                }
                // captured by load(), so no smart cast
                val into = release?.takeIf { RecordingUpload.hasRoom(count) } ?: return result("No recordings release with room", retry = true)
                val step = "Uploading ${file.name}"
                progress(step, file.name, 0, file.size)
                val sent = github.upload(into, file.name, file.size) { out ->
                    files.open(file).use { copyExactly(it, out, file.size) { n -> progress(step, file.name, n, file.size) } }
                }
                count++
                // checked against GitHub's own record, read again, not the upload's reply alone
                val asset = (sent ?: github.assets(into).firstOrNull { it.name == file.name })?.let { github.asset(it.id) }
                if (asset == null || !RecordingUpload.verified(asset, file.name, file.size)) {
                    if (asset != null && asset.state == "uploaded" && asset.size != file.size) { conflicts += file.name; held[file.name] = asset; continue }
                    return result("${file.name}: GitHub doesn't hold it whole yet", retry = true)
                }
                held[file.name] = asset
                uploaded += file.name
                if (files.delete(file)) deleted += file.name else kept += file.name
                finished++
                progress("Uploaded ${file.name}")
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
