package com.ehoeve.canlens

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehoeve.canlens.core.RemoteControl
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The exported receiver end to end: token, idempotent start and stop, status. No comma answers here, so the stream only tries to connect. */
@RunWith(AndroidJUnit4::class)
class RemoteControlReceiverTest {
    private val context = TestStore.context
    private lateinit var scenario: ActivityScenario<MainActivity>
    private var folder: String? = null

    @Before fun setUp() {
        Uploads.preferences(context).edit { putBoolean(AppModel.REMOTE_ENABLED, true); putString(AppModel.REMOTE_TOKEN, TOKEN) }
        // the app in front, as when the owner has just opened it; the background case needs the phone (battery Unrestricted)
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun tearDown() {
        send(RemoteControl.ACTION_STOP)
        folder?.let(TestStore::delete)
        scenario.close()
        Uploads.preferences(context).edit { remove(AppModel.REMOTE_ENABLED); remove(AppModel.REMOTE_TOKEN) }
    }

    /** An ordered broadcast to the receiver, as `am broadcast` sends one; its result code and JSON. */
    private fun send(action: String, token: String? = TOKEN, extras: Map<String, String> = emptyMap()): Pair<Int, JSONObject> {
        val done = CountDownLatch(1)
        var code = 0
        var data = "{}"
        val intent = Intent(action).setPackage(context.packageName)
        token?.let { intent.putExtra(RemoteControl.EXTRA_TOKEN, it) }
        extras.forEach { (k, v) -> intent.putExtra(k, v) }
        context.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { code = resultCode; data = resultData ?: "{}"; done.countDown() }
        }, null, Activity.RESULT_CANCELED, null, null)
        assertTrue("no answer to $action", done.await(10, TimeUnit.SECONDS))
        return code to JSONObject(data)
    }

    @Test fun refusesWithoutTheToken() {
        assertEquals(403, send(RemoteControl.ACTION_START, token = "wrong").first)
        assertEquals(403, send(RemoteControl.ACTION_STATUS, token = null).first)
        Uploads.preferences(context).edit { putBoolean(AppModel.REMOTE_ENABLED, false) }
        assertEquals("off in Settings", 403, send(RemoteControl.ACTION_START).first)
    }

    @Test fun startAndStopAreIdempotent() {
        val (stopCode, idle) = send(RemoteControl.ACTION_STOP)
        assertEquals(200, stopCode)
        assertEquals("already stopped", idle.getString("result"))

        val (startCode, started) = send(RemoteControl.ACTION_START, extras = mapOf(RemoteControl.EXTRA_SOURCE to "comma", RemoteControl.EXTRA_ADDRESS to "127.0.0.1:1"))
        assertEquals(started.toString(), 200, startCode)
        assertEquals("starting", started.getString("result"))
        val status = send(RemoteControl.ACTION_STATUS).second
        assertEquals("comma", status.getString("source"))

        // a second start: recording turned on (no frames came yet), then nothing more to do
        assertEquals(200, send(RemoteControl.ACTION_START).first)
        val recording = send(RemoteControl.ACTION_STATUS).second
        assertTrue(recording.toString(), !recording.isNull("recording"))
        folder = recording.getString("recording").substringBeforeLast('/')
        assertEquals("already recording", send(RemoteControl.ACTION_START).second.getString("result"))
        assertEquals("another source while one runs", 409, send(RemoteControl.ACTION_START, extras = mapOf(RemoteControl.EXTRA_SOURCE to "dashkit")).first)

        assertEquals("stopping", send(RemoteControl.ACTION_STOP).second.getString("result"))
        assertTrue(send(RemoteControl.ACTION_STATUS).second.isNull("source"))
    }

    private companion object { const val TOKEN = "emulator-test-token" }
}
