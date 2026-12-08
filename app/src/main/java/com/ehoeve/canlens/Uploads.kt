package com.ehoeve.canlens

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.ehoeve.canlens.core.AttemptLog
import com.ehoeve.canlens.core.FileStamp
import com.ehoeve.canlens.core.GitHubReleases
import com.ehoeve.canlens.core.LocalFile
import com.ehoeve.canlens.core.RecordingUpload
import com.ehoeve.canlens.core.RecordingUploader
import com.ehoeve.canlens.core.UploadProgress
import com.ehoeve.canlens.core.UploadFiles
import com.ehoeve.canlens.core.UrlHttp
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.text.SimpleDateFormat
import java.time.YearMonth
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Finished recordings go to a GitHub release ([RecordingUploader]) over Wi-Fi, and the phone's copy is deleted once
 * GitHub holds it whole. A [JobService] does it: Android starts it when an unmetered Wi-Fi network is up, also after the
 * app has gone, and backs off after a failure. Files the recorder still writes ([opened]) wait; so does everything while
 * a live stream runs (the comma's own Wi-Fi may be what the phone is on).
 */
object Uploads {
    const val ENABLED = "uploadEnabled"
    const val REPO = "uploadRepo"
    const val TOKEN = "githubToken"
    private const val STATUS = "uploadStatus"
    internal const val ATTEMPTS = "uploadAttempts"
    const val SPLIT = "recordSplitMiB"
    private const val JOB_ID = 62_404
    private const val TAG = "CANLensUpload"
    private const val CHANNEL = "upload"
    private const val NOTIFICATION_ID = 4
    /** How often the notification may change: each post wakes the system UI. */
    private const val REFRESH_MS = 1_000L
    private var postedAt = 0L

    /** Names of files being written: not finished, so not uploaded. */
    private val busy = HashSet<String>()
    @Volatile var streaming = false
    @Volatile private var running = false
    /** A file was finished while a pass ran: it looks again before it ends. */
    @Volatile private var again = false

    /** What the last pass did or is doing, for Settings. */
    var status by mutableStateOf(""); private set
    /** The pass under way (file, bytes, queue), null when none runs. */
    var progress by mutableStateOf<UploadProgress?>(null); private set

    /** Where a recording starts its next file ([RecordingUpload.SPLIT_CHOICES], MiB; 0: GitHub's limit). */
    fun splitMiB(context: Context) = preferences(context).getInt(SPLIT, RecordingUpload.DEFAULT_SPLIT_MIB)

    fun preferences(context: Context): SharedPreferences = context.getSharedPreferences("canlens", Context.MODE_PRIVATE)
    fun enabled(context: Context) = preferences(context).getBoolean(ENABLED, false)
    fun repo(context: Context) = preferences(context).getString(REPO, null)?.takeIf { it.isNotBlank() } ?: RecordingUpload.DEFAULT_REPO

    private fun say(context: Context, text: String) {
        val line = SimpleDateFormat("HH:mm", Locale.US).format(Date()) + " " + text
        status = line
        preferences(context).edit { putString(STATUS, line) }
    }

    /** The last status, also from before the app was started. */
    fun lastStatus(context: Context): String = status.ifEmpty { preferences(context).getString(STATUS, null).orEmpty() }

    fun opened(name: String) { synchronized(busy) { busy += name } }

    fun closed(context: Context, name: String) {
        synchronized(busy) { busy -= name }
        schedule(context)
    }

    fun streamStarted() { streaming = true }

    fun streamStopped(context: Context) { streaming = false; schedule(context) }

    /** Asks Android to run a pass once Wi-Fi is up. [now]: also when one is already waiting (its backoff starts over). */
    fun schedule(context: Context, now: Boolean = false) {
        if (!enabled(context)) return
        if (running) { again = true; return }
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        if (!now && jobs.getPendingJob(JOB_ID) != null) return
        // Wi-Fi only, and not one the phone was told is metered (a hotspot)
        val wifi = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, UploadJob::class.java))
            .setRequiredNetwork(wifi)
            .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            // still there after a restart of the phone
            .setPersisted(true)
            .build()
        runCatching { jobs.schedule(job) }.onFailure { say(context, "Couldn't schedule the upload: ${it.message}") }
    }

    fun cancel(context: Context) { context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID) }

    /** Files waiting to go: on the phone, wanted, finished. */
    fun waiting(context: Context): List<LocalFile> {
        val names = synchronized(busy) { busy.toSet() }
        return runCatching { MediaStoreFiles(context).list() }.getOrDefault(emptyList())
            .filter { !it.pending && it.name !in names && RecordingUpload.wanted(it.relativePath, it.name, it.size) }
    }

    /** One pass, on the job's thread. True: try again later (backoff). */
    fun run(context: Context, params: JobParameters, stop: () -> Boolean, onHttp: (UrlHttp) -> Unit): Boolean {
        val token = SecretStore(preferences(context)).get(TOKEN)
        val repo = repo(context)
        when {
            !enabled(context) -> return false
            token.isEmpty() -> { say(context, "No GitHub token: nothing uploaded"); return false }
            !RecordingUpload.validRepo(repo) -> { say(context, "Repository \"$repo\" isn't owner/name"); return false }
            // the end of the stream asks again
            streaming -> { say(context, "Waiting: a live stream is running"); return false }
        }
        running = true
        try {
            while (true) {
                again = false
                val http = UrlHttp { url -> (params.network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection }
                onHttp(http)
                val uploader = RecordingUploader(
                    GitHubReleases(repo, token, http), MediaStoreFiles(context),
                    { YearMonth.now().let { it.year to it.monthValue } }, PrefAttempts(preferences(context)),
                )
                val result = uploader.run(busy = { synchronized(busy) { busy.toSet() } }, stop = { stop() || streaming }) { show(context, it) }
                val done = buildList {
                    if (result.uploaded.isNotEmpty()) add("uploaded ${result.uploaded.size}")
                    if (result.deleted.isNotEmpty()) add("deleted ${result.deleted.size} from the phone")
                    if (result.kept.isNotEmpty()) add("kept ${result.kept.size} on the phone (no right to delete: All files access)")
                    if (result.conflicts.isNotEmpty()) add("left ${result.conflicts.size} (size or digest differs): ${result.conflicts.take(3).joinToString()}")
                    if (result.failed.isNotEmpty()) add("failed ${result.failed.size}: ${result.failed.take(3).joinToString()}")
                    if (result.skipped.isNotEmpty()) add("left ${result.skipped.size} for the next pass")
                }.joinToString("; ")
                when {
                    result.stopped -> { say(context, (done.ifEmpty { "Nothing sent" }) + "; paused"); return false }
                    result.problem != null -> {
                        say(context, listOf(done, result.problem + if (result.retry) "; trying again later" else "").filter { it.isNotEmpty() }.joinToString("; "))
                        Log.w(TAG, "upload stopped: ${result.problem}")
                        return result.retry
                    }
                    !again -> {
                        val line = done.ifEmpty { "Up to date" }
                        say(context, if (result.retry) "$line; trying again later" else line)
                        return result.retry
                    }
                    else -> if (done.isNotEmpty()) say(context, done)
                }
            }
        } finally {
            running = false
            progress = null
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /** The pass's progress: for Settings at once, in the notification at most every [REFRESH_MS] unless the file changed. */
    private fun show(context: Context, p: UploadProgress) {
        val fileChanged = progress?.file != p.file
        progress = p
        val now = SystemClock.elapsedRealtime()
        if (!fileChanged && now - postedAt < REFRESH_MS) return
        postedAt = now
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Recordings upload", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val queue = "${p.done} done, ${p.waiting} waiting" + if (p.failed.isNotEmpty()) ", ${p.failed.size} failed" else ""
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentTitle(p.file?.let { "Uploading $it" } ?: "Uploading recordings")
            .setContentText(if (p.total > 0) "${mib(p.sent)} of ${mib(p.total)} · $queue" else "${p.step} · $queue")
        if (p.total > 0) builder.setProgress(1000, (p.fraction * 1000).toInt(), false) else builder.setProgress(0, 0, true)
        runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }
    }

    fun mib(bytes: Long) = "%.1f MiB".format(Locale.US, bytes / (1024.0 * 1024.0))
}

/** Rejected uploads, kept across passes: `name<TAB>count` per line. Names have no tabs. */
internal class PrefAttempts(private val prefs: SharedPreferences) : AttemptLog {
    private val lock = Any()

    private fun read(): LinkedHashMap<String, Int> {
        val map = LinkedHashMap<String, Int>()
        for (line in prefs.getString(Uploads.ATTEMPTS, null).orEmpty().lineSequence()) {
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            val n = line.substring(tab + 1).toIntOrNull() ?: continue
            if (n > 0) map[line.substring(0, tab)] = n
        }
        return map
    }

    private fun write(map: Map<String, Int>) {
        prefs.edit(commit = true) { putString(Uploads.ATTEMPTS, map.entries.joinToString("\n") { "${it.key}\t${it.value}" }) }
    }

    override fun count(name: String) = synchronized(lock) { read()[name] ?: 0 }

    override fun increment(name: String) = synchronized(lock) {
        val map = read()
        val n = (map[name] ?: 0) + 1
        map[name] = n
        write(map)
        n
    }

    override fun clear(name: String) = synchronized(lock) {
        val map = read()
        if (map.remove(name) != null) write(map)
    }
}

/** The recordings under `Download/CANLens/` that MediaStore lists: the app's own, and with All files access everyone's. */
class MediaStoreFiles(private val context: Context) : UploadFiles {
    private val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    private fun columns(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) arrayOf(
        MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.GENERATION_MODIFIED,
    ) else arrayOf(
        MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING,
    )

    override fun list(): List<LocalFile> {
        val out = ArrayList<LocalFile>()
        context.contentResolver.query(collection, columns(), "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(Environment.DIRECTORY_DOWNLOADS + "/CANLens/%"), null)?.use { c ->
            val modAt = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val pendAt = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val genAt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) c.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED) else -1
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: continue
                val path = c.getString(2) ?: continue
                // the size of the file itself: MediaStore's column can lag behind a file just closed
                if (!RecordingUpload.wanted(path, name, 1)) continue
                val size = runCatching { context.contentResolver.openFileDescriptor(uri(id), "r")?.use { it.statSize } }.getOrNull() ?: continue
                out += LocalFile(id.toString(), path, name, size,
                    modified = if (modAt >= 0) c.getLong(modAt) else 0L,
                    generation = if (genAt >= 0) c.getLong(genAt) else 0L,
                    pending = pendAt >= 0 && c.getInt(pendAt) == 1)
            }
        }
        return out
    }

    private fun uri(id: Long) = ContentUris.withAppendedId(collection, id)

    override fun open(file: LocalFile): InputStream =
        context.contentResolver.openInputStream(uri(file.key.toLong())) ?: throw IOException("Can't read ${file.name}")

    override fun stat(file: LocalFile): FileStamp? {
        val id = file.key.toLongOrNull() ?: return null
        val u = uri(id)
        val size = runCatching { context.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } }.getOrNull() ?: return null
        val cols = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) arrayOf(
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.GENERATION_MODIFIED,
        ) else arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING)
        val cursor = context.contentResolver.query(u, cols, null, null, null) ?: return null
        return cursor.use { c ->
            if (!c.moveToFirst()) return null
            FileStamp(size, c.getLong(0), if (c.columnCount > 2) c.getLong(2) else 0L, c.getInt(1) == 1)
        }
    }

    /** Refuses when the file's size or change markers moved since it was listed. */
    override fun delete(file: LocalFile): Boolean {
        if (stat(file) != file.stamp()) return false
        return runCatching { context.contentResolver.delete(uri(file.key.toLong()), null, null) > 0 }.getOrDefault(false)
    }
}

/** Runs [Uploads.run] off the main thread; Android stops it when Wi-Fi goes, and starts it again later. */
class UploadJob : JobService() {
    @Volatile private var stopped = false
    @Volatile private var http: UrlHttp? = null

    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        thread(name = "upload") {
            val again = runCatching { Uploads.run(applicationContext, params, { stopped }) { http = it } }.getOrDefault(true)
            if (!stopped) jobFinished(params, again)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        http?.abort()
        // Android runs it again when the network is back
        return true
    }
}
