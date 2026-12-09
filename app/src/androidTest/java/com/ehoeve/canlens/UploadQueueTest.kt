package com.ehoeve.canlens

import android.net.NetworkCapabilities
import android.app.job.JobInfo
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehoeve.canlens.core.AttemptLog
import com.ehoeve.canlens.core.GitHubReleases
import com.ehoeve.canlens.core.Http
import com.ehoeve.canlens.core.HttpReply
import com.ehoeve.canlens.core.MemoryAttempts
import com.ehoeve.canlens.core.RecordingUpload
import com.ehoeve.canlens.core.RecordingUploader
import com.ehoeve.canlens.core.hashStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URLDecoder
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The upload queue against a GitHub in memory, with the phone side real: [MediaStoreFiles] on files in
 * `Download/CANLens/comma/`. The REST rules themselves are covered in `:core` (`UploadTest`).
 */
@RunWith(AndroidJUnit4::class)
class UploadQueueTest {
    /** GitHub's release API for `owner/logs`: one `recordings` release. */
    private class FakeGitHub : Http {
        class Asset(val id: Long, val name: String, val size: Long, val digest: String)
        val assets = ArrayList<Asset>()
        val calls = ArrayList<String>()
        var private = true
        /** Stored with a digest that is not the bytes' own. */
        var wrongDigest = false
        /** Names answered with a 422 that is not a duplicate. */
        var reject = setOf<String>()
        private var nextId = 1000L

        private fun json(a: Asset) = """{"id":${a.id},"name":"${a.name}","size":${a.size},"state":"uploaded","digest":"${a.digest}"}"""

        @Synchronized
        override fun send(method: String, url: String, headers: Map<String, String>, length: Long, body: ((OutputStream) -> Unit)?): HttpReply {
            calls += "$method $url"
            val path = url.substringAfter("/repos/owner/logs").substringBefore('?')
            return when {
                method == "GET" && path.isEmpty() -> HttpReply(200, """{"private":$private}""")
                method == "GET" && path == "/releases" -> HttpReply(200, """[{"id":1,"tag_name":"recordings"}]""")
                method == "GET" && path == "/releases/1/assets" -> HttpReply(200, assets.joinToString(",", "[", "]") { json(it) })
                method == "GET" && path.startsWith("/releases/assets/") ->
                    assets.firstOrNull { it.id == path.substringAfterLast('/').toLong() }?.let { HttpReply(200, json(it)) } ?: HttpReply(404, "{}")
                method == "DELETE" && path.startsWith("/releases/assets/") -> {
                    assets.removeAll { it.id == path.substringAfterLast('/').toLong() }
                    HttpReply(204, "")
                }
                method == "POST" && url.startsWith("https://uploads.github.com/") -> {
                    val name = URLDecoder.decode(url.substringAfter("name=").substringBefore('&'), "UTF-8")
                    if (name in reject) return HttpReply(422, """{"message":"Validation Failed","errors":[{"code":"invalid"}]}""")
                    if (assets.any { it.name == name }) return HttpReply(422, """{"message":"Validation Failed","errors":[{"code":"already_exists"}]}""")
                    val data = ByteArrayOutputStream().also { body!!(it) }.toByteArray()
                    assertEquals(length, data.size.toLong())
                    val sha = if (wrongDigest) "0".repeat(64) else hashStream(data.inputStream()).first
                    val a = Asset(nextId++, name, data.size.toLong(), "sha256:$sha")
                    assets += a
                    HttpReply(201, json(a))
                }
                else -> HttpReply(404, """{"message":"Not Found"}""")
            }
        }

        fun uploadsOf(name: String) = calls.count { it.startsWith("POST https://uploads.github.com/") && it.contains("name=$name") }
    }

    private val tag = "emutest" + Random.nextInt(1_000_000)
    private val folder = "comma/$tag"
    private val gh = FakeGitHub()

    private fun put(suffix: String, size: Int = 4096, pending: Boolean = false): String {
        val name = "$tag-$suffix.log.zst"
        TestStore.put(folder, name, Random.nextBytes(size), pending)
        return name
    }

    private fun onPhone() = TestStore.list(folder).map { it.name }.toSet()

    private fun pass(attempts: AttemptLog = MemoryAttempts(), busy: Set<String> = emptySet()) =
        RecordingUploader(GitHubReleases("owner/logs", "t0ken", gh), MediaStoreFiles(TestStore.context), { 2026 to 12 }, attempts)
            .run(busy = { busy })

    @Before fun clean() { TestStore.delete(folder) }

    @After fun cleanUp() {
        TestStore.delete(folder)
        Uploads.preferences(TestStore.context).edit { remove(Uploads.ENABLED); remove(Uploads.CELLULAR) }
        Uploads.cancel(TestStore.context)
    }

    @Test fun uploadsThenDeletesOnlyWhatGitHubVerified() {
        val a = put("a")
        val b = put("b", size = 70_000)
        val result = pass()
        assertTrue(result.toString(), result.uploaded.containsAll(listOf(a, b)))
        assertTrue(result.toString(), result.deleted.containsAll(listOf(a, b)))
        assertEquals(emptySet<String>(), onPhone())
        assertEquals(setOf(a, b), gh.assets.map { it.name }.toSet())
    }

    @Test fun keepsThePhoneCopyWhenTheDigestDiffers() {
        val a = put("a")
        gh.wrongDigest = true
        val result = pass()
        assertFalse(result.toString(), a in result.deleted)
        assertEquals(setOf(a), onPhone())
    }

    @Test fun leavesPendingAndBusyFiles() {
        val pending = put("pending", pending = true)
        val busy = put("busy")
        val result = pass(busy = setOf(busy))
        assertEquals(0, gh.uploadsOf(pending))
        assertEquals(0, gh.uploadsOf(busy))
        assertFalse(result.toString(), busy in result.deleted || pending in result.deleted)
        assertEquals(setOf(pending, busy), onPhone())
    }

    @Test fun refusesAPublicRepository() {
        val a = put("a")
        gh.private = false
        val result = pass()
        assertNotNull(result.problem)
        assertTrue(result.problem!!, result.problem!!.contains("public"))
        assertFalse(result.retry)
        assertEquals(0, gh.uploadsOf(a))
        assertEquals(setOf(a), onPhone())
    }

    @Test fun triesARejectedFileAtMostThreeTimes() {
        val a = put("a")
        gh.reject = setOf(a)
        val attempts = MemoryAttempts()
        repeat(RecordingUpload.FILE_ATTEMPTS + 2) { pass(attempts) }
        assertEquals(RecordingUpload.FILE_ATTEMPTS, gh.uploadsOf(a))
        assertEquals(setOf(a), onPhone())
    }

    @Test fun jobWaitsForUnmeteredWifiUnlessCellularIsAllowed() {
        val context = TestStore.context
        Uploads.preferences(context).edit { putBoolean(Uploads.ENABLED, true); putBoolean(Uploads.CELLULAR, false) }
        val wifi = Uploads.jobInfo(context)
        assertTrue(wifi.isPersisted)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, wifi.backoffPolicy)
        assertEquals(60_000L, wifi.initialBackoffMillis)
        val wifiNet = wifi.requiredNetwork!!
        assertTrue(wifiNet.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertTrue(wifiNet.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))

        Uploads.preferences(context).edit { putBoolean(Uploads.CELLULAR, true) }
        val any = Uploads.jobInfo(context).requiredNetwork!!
        assertFalse(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertFalse(any.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertTrue(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING))
        assertTrue(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }
}
