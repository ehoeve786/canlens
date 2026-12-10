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
        // with no model yet nothing runs: a refusal, a status or a stop is answered without making one
        val d = RemoteControl.decide(intent.action, intent.getStringExtra(RemoteControl.EXTRA_TOKEN),
            prefs.getString(AppModel.REMOTE_TOKEN, "").orEmpty(), prefs.getBoolean(AppModel.REMOTE_ENABLED, false),
            intent.getStringExtra(RemoteControl.EXTRA_SOURCE), if (app.hasModel) app.model.remoteState() else RemoteControl.State.IDLE)
        if (d.command == Command.NONE) return d.code to d.body
        val dashKit = d.source == LiveSource.DASHKIT.name.lowercase()
        // its USB access would need a dialog, which nothing on screen can show: said now, not after a "starting"
        if (d.command == Command.START && dashKit) DashKitUsb.notReady(app)?.let { return 409 to RemoteControl.error(it) }
        val live = app.model.live
        return try {
            when (d.command) {
                Command.STOP -> live.stop()
                Command.RECORD -> live.setRecording(true)
                else -> if (dashKit) live.startDashKit()
                    else live.startComma(intent.getStringExtra(RemoteControl.EXTRA_ADDRESS).orEmpty())
            }
            d.code to d.body
        } catch (e: Exception) {
            // Android 12+ refuses a foreground service started from the background unless the app is exempt (battery use Unrestricted)
            val hint = if (e is IllegalStateException) " (set CANLens's battery use to Unrestricted so it may start from the background)" else ""
            503 to RemoteControl.error((e.message ?: e.javaClass.simpleName) + hint)
        }
    }

    private companion object { const val TAG = "CANLensRemote" }
}
