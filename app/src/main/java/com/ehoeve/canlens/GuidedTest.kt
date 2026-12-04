package com.ehoeve.canlens

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Talks the driver through a test in the car, hands-free: it says each step, waits a moment for it to be done and
 * drops a marker named after it, then runs the whole test a second time so Decode can check that a bit changed at
 * every repeat. A step is what to say and the marker note; notes end in a word Decode pairs up (on/off, open/closed).
 */
class GuidedTest(context: Context, private val scope: CoroutineScope, private val mark: (String) -> Unit) {
    private val app = context.applicationContext
    /** What it is doing, e.g. "Doors · 3/24", or null when no test runs. */
    var running by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private var spoken = 0
    /** The speech engine while a test runs: bound only then, not for as long as the app lives. */
    private var speech: TextToSpeech? = null

    /** [pause]: seconds between steps; a cable takes longer to plug in than a switch to flip. */
    fun start(name: String, steps: List<Pair<String, String>>, pause: Int = 4) {
        stop()
        val all = steps + steps
        job = scope.launch {
            var engine: TextToSpeech? = null
            try {
                val opened = openSpeech().also { engine = it }
                suspend fun speak(text: String) = say(opened, text)
                speak("$name test. Do each step when I say it.")
                delay(1500)
                for ((index, step) in all.withIndex()) {
                    running = "$name · ${index + 1}/${all.size}"
                    speak(step.first)
                    // the marker a moment after the prompt: Decode looks from 1 s before to 2 s after it
                    delay(1000)
                    mark(step.second)
                    delay(pause * 1000L)
                }
                speak("Done. Stop the recording, then run Decode again.")
            } finally { running = null; release(engine) }
        }
    }

    fun stop() { job?.cancel(); job = null; speech?.let(::release) }

    /** For good, when the app goes. */
    fun close() = stop()

    /** A speech engine once it is ready, or null when it isn't in 5 s (the test then runs silently, markers and all). */
    private suspend fun openSpeech(): TextToSpeech? {
        val ready = CompletableDeferred<Boolean>()
        val engine = TextToSpeech(app) { ready.complete(it == TextToSpeech.SUCCESS) }
        speech = engine
        val ok = try { withTimeoutOrNull(5_000) { ready.await() } == true } catch (e: CancellationException) { release(engine); throw e }
        return if (ok) engine else { release(engine); null }
    }

    private fun release(engine: TextToSpeech?) {
        engine ?: return
        runCatching { engine.stop(); engine.shutdown() }
        if (speech === engine) speech = null
    }

    /** Speaks [text] and returns when it has been said (at once when speech isn't available, after 15 s at most). */
    private suspend fun say(speech: TextToSpeech?, text: String) {
        if (speech == null) return
        // an engine that drops the utterance without a word doesn't hold the test up
        withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine<Unit> { done ->
                // the callbacks come on the engine's thread: resumed once, and only for this utterance (not one it flushed)
                val id = "step${++spoken}"
                val once = AtomicBoolean()
                val finish: (String?) -> Unit = { of -> if (of == id && once.compareAndSet(false, true) && done.isActive) done.resume(Unit) }
                speech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) = finish(utteranceId)
                    override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
                    @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) = finish(utteranceId)
                })
                done.invokeOnCancellation { speech.stop() }
                if (speech.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) finish(id)
            }
        }
    }

    companion object {
        private fun pair(thing: String, first: String, second: String, firstWord: String, secondWord: String) =
            listOf("$first $thing" to "$thing $firstWord", "$second $thing" to "$thing $secondWord")

        val SCRIPTS: Map<String, List<Pair<String, String>>> = linkedMapOf(
            "Doors" to listOf("driver door", "passenger door", "rear left door", "rear right door", "trunk", "frunk")
                .flatMap { pair(it, "Open the", "Close the", "open", "closed") },
            "Lights" to listOf("headlights", "high beams", "hazard lights", "left indicator", "right indicator")
                .flatMap { pair(it, "Turn on the", "Turn off the", "on", "off") },
            "Climate" to pair("fan speed", "Turn up the", "Turn down the", "up", "down") +
                listOf("climate", "A C", "recirculation", "front defrost", "rear defrost").flatMap { pair(it, "Turn on", "Turn off", "on", "off") },
            "Seats" to listOf("driver seat heater", "passenger seat heater", "steering wheel heater")
                .flatMap { pair(it, "Turn on the", "Turn off the", "on", "off") },
            "Windows" to listOf("driver window", "passenger window", "rear left window", "rear right window")
                .flatMap { pair(it, "Lower the", "Raise the", "down", "up") },
            "Wipers" to pair("wipers", "Turn on the", "Turn off the", "on", "off") + pair("washer", "Press the", "Release the", "pressed", "released"),
            "Passenger" to listOf("Passenger, sit in the front seat" to "passenger in", "Passenger, get out of the front seat" to "passenger out"),
            "Charging" to listOf("Open the charge port" to "charge port open", "Plug in the cable" to "cable in", "Unplug the cable" to "cable out", "Close the charge port" to "charge port closed"),
        )

        /** The user's own test from [text]: a step per line, said as written and noted as written ("sunroof open"). */
        fun custom(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { it to it }
    }
}
