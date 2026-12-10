package com.ehoeve.canlens.core

/**
 * Starting and stopping a live recording from another app (PocketPilot rules: the owner walks up to the car, walks away).
 * The app's exported receiver passes each broadcast here and does what [decide] says. Only with *Remote start* on in
 * Settings, and only with its own token (not the local API's). Start while a stream of that source runs and stop while
 * idle change nothing; status changes nothing.
 */
object RemoteControl {
    const val ACTION_START = "com.ehoeve.canlens.action.LIVE_START"
    const val ACTION_STOP = "com.ehoeve.canlens.action.LIVE_STOP"
    const val ACTION_STATUS = "com.ehoeve.canlens.action.LIVE_STATUS"
    const val EXTRA_TOKEN = "token"
    /** `comma` (default) or `dashkit`. */
    const val EXTRA_SOURCE = "source"
    /** Optional, for `comma`: where it is, as in the live sheet; empty for where it was found last. */
    const val EXTRA_ADDRESS = "address"
    val SOURCES = setOf("comma", "dashkit")

    /**
     * The live stream as the app has it: [source] null when none runs; [recording] the file being written, if any yet;
     * [armed] when a recording will start at the stream's first frame (no file before that).
     */
    data class State(val source: String?, val recording: String?, val frames: Long, val flowing: Boolean, val armed: Boolean = false) {
        companion object { val IDLE = State(null, null, 0, false) }
    }

    enum class Command { NONE, START, STOP, RECORD }

    /** What to do, and the answer (HTTP-like [code], JSON [body]) for the caller. [source] is set for [Command.START]. */
    data class Decision(val command: Command, val code: Int, val body: String, val source: String? = null)

    fun decide(action: String?, given: String?, token: String, enabled: Boolean, source: String?, state: State): Decision {
        if (!enabled) return refuse(403, "remote start is off: turn it on in CANLens › Settings › Remote start")
        if (token.isEmpty() || given.isNullOrEmpty() || !ApiAccess.same(given, token))
            return refuse(403, "wrong or missing token")
        return when (action) {
            ACTION_STATUS -> Decision(Command.NONE, 200, answer("status", state))
            ACTION_STOP ->
                if (state.source == null) Decision(Command.NONE, 200, answer("already stopped", state))
                else Decision(Command.STOP, 200, answer("stopping", state))
            ACTION_START -> {
                val wanted = source?.trim()?.lowercase()?.ifEmpty { null } ?: "comma"
                when {
                    wanted !in SOURCES -> refuse(400, "source must be comma or dashkit, not \"$source\"")
                    state.source == null -> Decision(Command.START, 200, answer("starting", state), wanted)
                    state.source != wanted -> refuse(409, "a ${state.source} stream is running: stop it first")
                    state.recording == null && !state.armed -> Decision(Command.RECORD, 200, answer("recording", state))
                    else -> Decision(Command.NONE, 200, answer("already recording", state))
                }
            }
            else -> refuse(400, "unknown action \"$action\": $ACTION_START, $ACTION_STOP or $ACTION_STATUS")
        }
    }

    /** The JSON a caller gets: what was done and the state before it ([status] answers with the state now). */
    fun answer(result: String, state: State): String = Json.obj(
        "result" to Json.str(result),
        "source" to (state.source?.let { Json.str(it) } ?: "null"),
        "recording" to (state.recording?.let { Json.str(it) } ?: "null"),
        "frames" to state.frames.toString(),
        "flowing" to state.flowing.toString(),
    )

    /** `{"error": why}`, escaped. */
    fun error(why: String): String = Json.obj("error" to Json.str(why))

    private fun refuse(code: Int, why: String) = Decision(Command.NONE, code, error(why))
}
