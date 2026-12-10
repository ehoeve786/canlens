package com.ehoeve.canlens.core

import com.ehoeve.canlens.core.RemoteControl.Command
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlTest {
    private val idle = RemoteControl.State.IDLE
    private val recordingComma = RemoteControl.State("comma", "comma/can-log-comma-1/can-log-comma-1.log.zst", 1200, true)
    private val streamingNoFile = RemoteControl.State("comma", null, 10, true)

    private fun decide(action: String?, state: RemoteControl.State = idle, given: String? = "t0k", enabled: Boolean = true, source: String? = null) =
        RemoteControl.decide(action, given, "t0k", enabled, source, state)

    @Test
    fun refusedWhenOffOrWithoutTheToken() {
        assertEquals(403, decide(RemoteControl.ACTION_START, enabled = false).code)
        assertEquals(403, decide(RemoteControl.ACTION_START, given = null).code)
        assertEquals(403, decide(RemoteControl.ACTION_START, given = "").code)
        assertEquals(403, decide(RemoteControl.ACTION_START, given = "t0kx").code)
        assertEquals("an empty stored token grants nothing", 403, RemoteControl.decide(RemoteControl.ACTION_STATUS, "", "", true, null, idle).code)
        assertEquals(Command.NONE, decide(RemoteControl.ACTION_STOP, recordingComma, enabled = false).command)
    }

    @Test
    fun startIsIdempotent() {
        val start = decide(RemoteControl.ACTION_START)
        assertEquals(Command.START, start.command)
        assertEquals("comma", start.source)
        assertEquals(Command.START, decide(RemoteControl.ACTION_START, source = "DashKit").command)
        assertEquals("dashkit", decide(RemoteControl.ACTION_START, source = " DashKit ").source)
        assertEquals("already recording: no-op", Command.NONE, decide(RemoteControl.ACTION_START, recordingComma).command)
        assertEquals("streaming without a file: recording turned on", Command.RECORD, decide(RemoteControl.ACTION_START, streamingNoFile).command)
        assertEquals("waiting for the first frame to record: no empty file now", Command.NONE,
            decide(RemoteControl.ACTION_START, streamingNoFile.copy(frames = 0, armed = true)).command)
        assertEquals("another source runs", 409, decide(RemoteControl.ACTION_START, recordingComma, source = "dashkit").code)
        assertEquals(400, decide(RemoteControl.ACTION_START, source = "usb").code)
    }

    @Test
    fun stopIsIdempotent() {
        assertEquals(Command.STOP, decide(RemoteControl.ACTION_STOP, recordingComma).command)
        val idleStop = decide(RemoteControl.ACTION_STOP)
        assertEquals(Command.NONE, idleStop.command)
        assertEquals(200, idleStop.code)
        assertTrue(idleStop.body.contains("already stopped"))
    }

    @Test
    fun statusReportsTheStream() {
        val s = decide(RemoteControl.ACTION_STATUS, recordingComma)
        assertEquals(Command.NONE, s.command)
        val json = Json.parse(s.body).asObj!!
        assertEquals("comma", json["source"]?.asStr)
        assertEquals("comma/can-log-comma-1/can-log-comma-1.log.zst", json["recording"]?.asStr)
        assertNull(Json.parse(decide(RemoteControl.ACTION_STATUS).body).asObj!!["source"]?.asStr)
        assertEquals(400, decide("com.ehoeve.canlens.action.SOMETHING").code)
        assertEquals(400, decide(null).code)
    }
}
