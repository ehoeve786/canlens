package com.ehoeve.canlens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.ehoeve.canlens.core.RemoteControl
import com.ehoeve.canlens.core.RemoteControl.Command

/**
 * Start, stop and status of a live recording for another app (a PocketPilot rule), as explicit broadcasts to this
 * package with the *Remote start* token ([RemoteControl] decides). The answer is the broadcast's result: code (200, 400,
 * 403, 409, 503) and JSON data, which `am broadcast` prints. Runs on the main thread, where the stream is started.
 */
class RemoteControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (code, body) = handle(context.applicationContext as CanLensApp, intent)
        Log.w(TAG, "${intent.action} -> $code $body")
        if (isOrderedBroadcast) setResult(code, body, null)
    }

    private fun handle(app: CanLensApp, intent: Intent): Pair<Int, String> {
        val prefs = Uploads.preferences(app)
        fun decide(state: RemoteControl.State) = RemoteControl.decide(intent.action, intent.getStringExtra(RemoteControl.EXTRA_TOKEN),
            prefs.getString(AppModel.REMOTE_TOKEN, "").orEmpty(), prefs.getBoolean(AppModel.REMOTE_ENABLED, false),
            intent.getStringExtra(RemoteControl.EXTRA_SOURCE), state)
        // with no model yet nothing runs: a refusal, a status or a stop is answered without making one
        if (!app.hasModel) {
            val first = decide(RemoteControl.State(null, null, 0, false))
            if (first.command == Command.NONE) return first.code to first.body
            app.remoteStart = true
        }
        val model = app.model
        val d = decide(model.remoteState())
        return try {
            when (d.command) {
                Command.NONE -> Unit
                Command.STOP -> model.live.stop()
                Command.RECORD -> model.live.setRecording(true)
                Command.START -> if (d.source == "dashkit") model.live.startDashKit()
                    else model.live.startComma(intent.getStringExtra(RemoteControl.EXTRA_ADDRESS).orEmpty())
            }
            d.code to d.body
        } catch (e: Exception) {
            // Android 12+ refuses a foreground service started from the background unless the app is exempt (battery use Unrestricted)
            if (d.command == Command.START) model.live.stop()
            val why = (e.message ?: e.javaClass.simpleName).replace("\\", "/").replace("\"", "'")
            val hint = if (e is IllegalStateException) " (set CANLens's battery use to Unrestricted so it may start from the background)" else ""
            503 to "{\"error\":\"$why$hint\"}"
        }
    }

    private companion object { const val TAG = "CANLensRemote" }
}
