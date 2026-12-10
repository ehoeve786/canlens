package com.ehoeve.canlens

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Launch, rotation, and a log through the Messages, Message and Decode everything screens. */
@RunWith(AndroidJUnit4::class)
class AppScreensTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val folder = "emutest-fixtures"

    private val model: AppModel get() = (compose.activity.application as CanLensApp).model

    /** The model is the process's ([CanLensApp]), shared with the tests before: each test starts with no stream and no log. */
    @Before fun fresh() { compose.runOnUiThread { model.live.stop(); model.closeLogs() } }

    @After fun cleanUp() { TestStore.delete(folder) }

    private fun has(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /**
     * The first screen: with no log, the start screen (Open logs, Live stream); with one (a session restored by an
     * earlier test), the Messages chips.
     */
    private fun messagesScreen() {
        compose.waitUntil(10_000) { has("Open logs") || has("Live") }
        if (has("Open logs")) {
            compose.onNodeWithText("Read a CAN bus").assertIsDisplayed()
            compose.onNodeWithText("Live stream").assertExists()
        } else for (chip in listOf("Open", "Live", "Decode")) compose.onNodeWithText(chip).assertExists()
    }

    @Test fun launchesAndSurvivesRotation() {
        messagesScreen()
        compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        compose.waitForIdle()
        messagesScreen()
        compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        compose.waitForIdle()
        messagesScreen()
    }

    /** "Read the screen" crashed builds ≤ 351 and was removed in #49: no chip, no camera permission. */
    @Test fun readTheScreenIsGone() {
        compose.onAllNodesWithText("Read the screen", substring = true).assertCountEquals(0)
        val info = compose.activity.packageManager.getPackageInfo(compose.activity.packageName, PackageManager.GET_PERMISSIONS)
        assertFalse(info.requestedPermissions.orEmpty().contains(Manifest.permission.CAMERA))
    }

    @Test fun opensALogAndDecodesIt() {
        val uri = TestStore.put(folder, "decode-fixture.log", fixture().toByteArray())
        // a session restored at start loads first; ours replaces it
        TestStore.waitFor(10_000, "startup idle") { !model.busy }
        compose.runOnUiThread { model.openLogs(listOf(uri)) }
        TestStore.waitFor(20_000, "log loaded") { !model.busy && model.store.frameCount == FRAMES.toLong() }

        // Messages → Message tab: the frame's bits and the Share button
        compose.onNodeWithText("123").assertIsDisplayed().performClick()
        compose.onNodeWithText("Share").assertIsDisplayed()
        compose.onNodeWithText("Messages").performClick()

        // Decode everything: suggestions, and the report shared from that screen
        compose.onNodeWithText("Decode").performClick()
        compose.onNodeWithText("Decode everything").assertIsDisplayed()
        compose.onNodeWithText("Decode").performClick()
        compose.waitUntil(60_000) { compose.onAllNodesWithText("Share a report").fetchSemanticsNodes().isNotEmpty() }
        val report = runBlocking { model.signals.report() }
        assertTrue(report, report.contains("123"))
    }

    /**
     * A stream started while a log loads takes the store, and the load stops writing into it. Before, the load went on:
     * its frames (another clock) cut the store off, and the live stream kept one frame per connection (2026-12-10).
     */
    @Test fun streamStartedDuringALoadKeepsTheStore() {
        val gz = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gz).bufferedWriter().use { w ->
            for (i in 0 until 1_500_000) w.append('(').append((1_795_000_000L + i / 1000).toString()).append('.')
                .append((i % 1000 * 1000).toString().padStart(6, '0')).append(") can0 1").append(Integer.toHexString(i % 16)).append("0#").append("0102030405060708").append('\n')
        }
        val uri = TestStore.put(folder, "race-fixture.log.gz", gz.toByteArray())
        TestStore.waitFor(10_000, "startup idle") { !model.busy }
        compose.runOnUiThread { model.openLogs(listOf(uri)) }
        TestStore.waitFor(20_000, "log loading") { model.store.frameCount > 0 }
        // on the main thread, as a tap or the remote-start receiver would: the load is still running when the stream starts
        var loading = false
        compose.runOnUiThread { loading = model.busy; if (loading) model.live.startDashKit() }
        org.junit.Assume.assumeTrue("the log loaded before the stream could start", loading)
        TestStore.waitFor(60_000, "load ended") { !model.busy }
        compose.runOnUiThread {
            assertTrue(model.logs.isEmpty())
            assertEquals(0L, model.store.frameCount)
            assertFalse(model.store.truncated)
            model.live.stop()
        }
    }

    /** 20 s of candump on bus 0: 0x123 at 100 Hz (counter, two-second flag, ramp), 0x2A0 at 10 Hz (flag every 3 s). */
    private fun fixture(): String {
        val out = StringBuilder()
        var n = 0
        for (i in 0 until 2000) {
            val t = 1_795_000_000_000_000L + i * 10_000L
            val flag = (i / 200) % 2
            val ramp = i * 30
            out.append(line(t, 0x123, i and 0xFF, flag, ramp and 0xFF, ramp shr 8 and 0xFF, 0, 0, 0, 0)); n++
            if (i % 10 == 0) { out.append(line(t + 5_000, 0x2A0, 0x40, (i / 300) % 2, 0x12, 0x34)); n++ }
        }
        assertEquals(FRAMES, n)
        return out.toString()
    }

    private fun line(micros: Long, id: Int, vararg bytes: Int) =
        "(%d.%06d) can0 %03X#%s\n".format(micros / 1_000_000, micros % 1_000_000, id, bytes.joinToString("") { "%02X".format(it) })

    private companion object { const val FRAMES = 2200 }
}
