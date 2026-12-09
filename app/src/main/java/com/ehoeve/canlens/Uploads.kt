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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Environment
import android.os.PersistableBundle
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
import com.ehoeve.canlens.core.UploadRoute
import com.ehoeve.canlens.core.UrlHttp
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.time.YearMonth
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Finished recordings go to a GitHub release ([RecordingUploader]), and the phone's copy is deleted once
 * GitHub holds it whole. A [JobService] does it when the network rule is met ([UploadRoute]: unmetered Wi-Fi, or,
 * if the user allowed cellular, any validated network that is not roaming, with Wi-Fi preferred at run time).
 * It also runs after the app has gone, and backs off after a failure. Files the recorder still writes ([opened])
 * wait; so does everything while a live stream runs (the comma's own Wi-Fi may be what the phone is on).
 */
object Uploads {
    const val ENABLED = "uploadEnabled"
    const val REPO = "uploadRepo"
    const val TOKEN = "githubToken"
    private const val STATUS = "uploadStatus"
    internal const val ATTEMPTS = "uploadAttempts"
    const val SPLIT = "recordSplitMiB"
    /** Allow uploads over cellular. Off: the job stays unmetered Wi-Fi. */
    const val CELLULAR = "uploadCellular"
    /** Bumped when [CELLULAR] changes, so a job scheduled for the old rule does not upload. */
    private const val NET_EPOCH = "uploadNetEpoch"
    private const val NET_EXTRA = "uploadNet"
    /** 1 when the job was scheduled with cellular allowed. */
    private const val NET_CELL = "uploadNetCell"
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
    /** The exchange under way, so [reschedule] can stop it. */
    @Volatile private var active: UrlHttp? = null
    /** So a pass that lost the race with a newer one does not clear [running] or replace that job. */
    private val passGen = AtomicInteger()
    private val claimed = ThreadLocal.withInitial { 0 }
    private val gate = Any()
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
    fun allowCellular(context: Context) = preferences(context).getBoolean(CELLULAR, UploadRoute.ALLOW_CELLULAR_DEFAULT)
    fun repo(context: Context) = preferences(context).getString(REPO, null)?.takeIf { it.isNotBlank() } ?: RecordingUpload.DEFAULT_REPO

    private fun epoch(context: Context) = preferences(context).getInt(NET_EPOCH, 0)

    /** The job was scheduled for the network rule saved now. An older job must not upload. */
    fun sameRule(context: Context, params: JobParameters) = sameExtras(context, params.extras)

    private fun sameExtras(context: Context, extras: PersistableBundle) =
        extras.getInt(NET_EXTRA, 0) == epoch(context) && (extras.getInt(NET_CELL, 0) == 1) == allowCellular(context)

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

    /** Asks Android to run a pass once the network rule is met. [now]: also when one is already waiting (its backoff starts over). */
    fun schedule(context: Context, now: Boolean = false) {
        if (!enabled(context)) return
        if (running) { again = true; return }
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        val pending = jobs.getPendingJob(JOB_ID)
        // A pending job for a different cellular switch is replaced. App start heals one that was missed.
        if (!now && pending != null && sameExtras(context, pending.extras)) return
        putJob(context)
    }

    /**
     * The cellular switch changed. The waiting job is replaced. A pass that is running is stopped
     * (its job is cancelled by the replace) and does not upload on the old rule.
     */
    fun reschedule(context: Context) {
        if (!enabled(context)) return
        val stop = synchronized(gate) {
            preferences(context).edit { putInt(NET_EPOCH, epoch(context) + 1) }
            running
        }
        // JobScheduler is called outside [gate]: cancelling a running job waits for the main thread.
        if (stop) active?.abort()
        putJob(context)
    }

    private fun putJob(context: Context) {
        if (!enabled(context)) return
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return
        runCatching { jobs.schedule(jobInfo(context)) }.onFailure { say(context, "Couldn't schedule the upload: ${it.message}") }
    }

    /** Internal for the emulator tests, which read the network rule without a job running. */
    internal fun jobInfo(context: Context): JobInfo {
        val extras = PersistableBundle().apply {
            putInt(NET_EXTRA, epoch(context))
            putInt(NET_CELL, if (allowCellular(context)) 1 else 0)
        }
        return JobInfo.Builder(JOB_ID, ComponentName(context, UploadJob::class.java))
            .setRequiredNetwork(networkRequest(allowCellular(context)))
            .setExtras(extras)
            .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            // still there after a restart of the phone
            .setPersisted(true)
            .build()
    }

    /** [UploadRoute.jobRequest] as an Android request. Wi-Fi only is the request this used to build by hand. */
    private fun networkRequest(allowCellular: Boolean): NetworkRequest {
        val rule = UploadRoute.jobRequest(allowCellular)
        return NetworkRequest.Builder().apply {
            if (rule.internet) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (rule.validated) addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (rule.notMetered) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            if (rule.notRoaming) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
            if (rule.wifiOnly) addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // The builder already asks for a non-VPN network. Cellular uploads may use a VPN.
            if (!rule.notVpn) removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }.build()
    }

    /**
     * After [run] returns. A network-rule change completes the old job without asking Android to repeat it,
     * then schedules the new rule. [running] drops here, under [gate], so [reschedule] cannot miss the pass.
     * A newer pass (the rule already changed and a job for it is running) is left alone.
     */
    fun finishPass(context: Context, params: JobParameters, again: Boolean, stopped: Boolean, finish: (Boolean) -> Unit) {
        val id = claimed.get()
        claimed.set(0)
        val next = synchronized(gate) {
            val latest = id != 0 && passGen.get() == id
            if (latest) running = false
            when {
                !latest -> 0
                !sameRule(context, params) -> 1
                else -> 2
            }
        }
        when (next) {
            // A newer pass owns the job. Completing this one must not schedule over it.
            0 -> if (!stopped) finish(false)
            // Stopped: [reschedule] already replaced the job. Otherwise this pass schedules the new rule.
            1 -> if (!stopped) { finish(false); putJob(context) }
            else -> if (!stopped) finish(again)
        }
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
        claimed.set(passGen.incrementAndGet())
        running = true
        val token = SecretStore(preferences(context)).get(TOKEN)
        val repo = repo(context)
        when {
            !enabled(context) -> return false
            token.isEmpty() -> { say(context, "No GitHub token: nothing uploaded"); return false }
            !RecordingUpload.validRepo(repo) -> { say(context, "Repository \"$repo\" isn't owner/name"); return false }
            // the end of the stream asks again
            streaming -> { say(context, "Waiting: a live stream is running"); return false }
            // An old job (the switch changed) must not upload, and must not be retried on its old rule.
            !sameRule(context, params) -> return false
        }
        try {
            val connect = connection(context, params)
            if (!sameRule(context, params)) return false
            if (connect == null) {
                say(context, "No suitable network; trying again later")
                return true
            }
            while (true) {
                if (!sameRule(context, params)) return false
                again = false
                val http = UrlHttp(connect)
                active = http
                val result = try {
                    onHttp(http)
                    val uploader = RecordingUploader(
                        GitHubReleases(repo, token, http), MediaStoreFiles(context),
                        { YearMonth.now().let { it.year to it.monthValue } }, PrefAttempts(preferences(context)),
                    )
                    uploader.run(busy = { synchronized(busy) { busy.toSet() } }, stop = { stop() || streaming || !sameRule(context, params) }) { show(context, it) }
                } finally {
                    if (active === http) active = null
                }
                if (!sameRule(context, params)) return false
                val done = buildList {
                    if (result.uploaded.isNotEmpty()) add("uploaded ${result.uploaded.size}")
                    if (result.deleted.isNotEmpty()) add("deleted ${result.deleted.size} from the phone")
                    if (result.kept.isNotEmpty()) add("kept ${result.kept.size} on the phone (no right to delete: All files access)")
                    if (result.conflicts.isNotEmpty()) add("left ${result.conflicts.size} (size or digest differs): ${result.conflicts.take(3).joinToString()}")
                    if (result.failed.isNotEmpty()) add("failed ${result.failed.size}: ${result.failed.take(3).joinToString()}")
                    if (result.skipped.isNotEmpty()) add(RecordingUpload.skippedStatus(result.skipped))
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
            // [running] stays until [finishPass], so a switch flipped as this returns is not missed
            progress = null
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    /**
     * Where this pass's sockets go, or null when none is acceptable (retry later).
     * A job with no network does not fall back to the process default.
     */
    private fun connection(context: Context, params: JobParameters): ((URL) -> HttpURLConnection)? {
        val job = params.network ?: return null
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val raw = runCatching { cm?.allNetworks }.getOrNull() ?: emptyArray()
        val seen = raw.mapNotNull { n ->
            val caps = runCatching { cm?.getNetworkCapabilities(n) }.getOrNull() ?: return@mapNotNull null
            UploadRoute.Network(
                id = n.networkHandle,
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                roaming = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
            )
        }
        val choice = UploadRoute.choose(allowCellular(context), seen, job.networkHandle)
        val net = when (choice.bind) {
            UploadRoute.Bind.NONE -> null
            UploadRoute.Bind.JOB -> job
            UploadRoute.Bind.NETWORK -> raw.firstOrNull { it.networkHandle == choice.networkId }
        } ?: return null
        return { url -> net.openConnection(url) as HttpURLConnection }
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
        // by name, same as list(): a provider that doesn't return the projection in order would make
        // IS_PENDING look set (or the date look new) on every stat, and the file would never leave
        val cols = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) arrayOf(
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.GENERATION_MODIFIED,
        ) else arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING)
        val cursor = context.contentResolver.query(u, cols, null, null, null) ?: return null
        return cursor.use { c ->
            if (!c.moveToFirst()) return null
            val modAt = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val pendAt = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val genAt = c.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
            FileStamp(
                size,
                if (modAt >= 0) c.getLong(modAt) else 0L,
                if (genAt >= 0) c.getLong(genAt) else 0L,
                pendAt >= 0 && c.getInt(pendAt) == 1,
            )
        }
    }

    /** Refuses when the size changed or the recorder took the file back. Date and generation are not a change. */
    override fun delete(file: LocalFile): Boolean {
        val now = stat(file) ?: return false
        if (!now.sameContent(file.stamp())) return false
        return runCatching { context.contentResolver.delete(uri(file.key.toLong()), null, null) > 0 }.getOrDefault(false)
    }
}

/** Runs [Uploads.run] off the main thread. Android stops it when the network goes, and starts it again later. */
class UploadJob : JobService() {
    @Volatile private var stopped = false
    @Volatile private var http: UrlHttp? = null

    override fun onStartJob(params: JobParameters): Boolean {
        stopped = false
        thread(name = "upload") {
            val again = runCatching { Uploads.run(applicationContext, params, { stopped }) { http = it } }.getOrDefault(true)
            Uploads.finishPass(applicationContext, params, again, stopped) { retry ->
                if (!stopped) jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        http?.abort()
        // A job for an old network rule must not be put back. A lost network still retries.
        return Uploads.sameRule(applicationContext, params)
    }
}
