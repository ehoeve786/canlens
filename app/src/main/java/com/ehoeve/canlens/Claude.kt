package com.ehoeve.canlens

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Asks Claude (the Anthropic API, with the user's own key) what Decode's events were and what their fields mean, or how one message's bits fill in. */
object Claude {
    /** The model asked unless Settings names another. */
    const val DEFAULT_MODEL = "claude-opus-5-5"
    private const val SYSTEM = "You help reverse-engineer the CAN messages of the user's car. Each event is a moment when some " +
        "undocumented fields (labelled F1, F2, ...) changed together. You get every change of each field over the whole log, and " +
        "the same for the documented signals that changed around that moment. Say what happened at the event, and for each field " +
        "what the field itself means over the whole log: its states, not the moment (a bit that is 1 from getting in until " +
        "parking is \"drive ready\", not \"car powered down\"). Answer with only a JSON array, one object per event: " +
        "{\"event\": its number, \"name\": two to four plain words for what happened, \"why\": one short sentence naming the signals " +
        "that show it, \"fields\": [{\"field\": its label, \"name\": two to four plain words for what it means, \"values\": " +
        "{\"0\": \"OFF\", \"1\": \"READY\"} (a short upper-case name for each value it takes), \"same\": [labels of other fields of " +
        "this event in the same message that are really one field with it]}]}. Use \"unclear\" for any name you can't tell from the data: " +
        "never a placeholder (no letters or numbers to tell fields apart, no \"status flag A\"), and no words like flag or state that " +
        "only repeat what kind of field it is."

    /** For [AppModel.fillBits]: the layout and meaning of one message's bits that no DBC field covers. */
    const val FILL = "You help reverse-engineer one CAN message of the user's car. You get the fields its DBC already has, how each " +
        "bit no field covers behaved over the whole log, the fields a heuristic decoder proposes, documented signals elsewhere that " +
        "change at the same moments as those bits, and the user's markers (notes on moments, with this message's payload then). " +
        "Bit n is bit n % 8 of byte n / 8 (bit 0 the least significant). Start is a field's lowest bit; for a big-endian (Motorola) " +
        "field it is its most significant bit, as in a DBC. In a message with a multiplexor, a field marked page N is present only when " +
        "the multiplexor is N, so its bits are free on other pages. Propose fields for the uncovered bits only, none overlapping a DBC " +
        "field or each other on a page both are on. Answer with only a JSON array, one object per field: {\"start\": its start bit, " +
        "\"size\": bits, \"big_endian\": true only for a big-endian field, \"mux\": the page value, only for a field present on one page " +
        "of a multiplexed message, \"signed\": true or false, \"factor\": number, \"offset\": number, \"name\": two " +
        "to four plain words for what it means (counter, checksum included), \"values\": {\"0\": \"OFF\", \"1\": \"ON\"} (a short upper-case " +
        "name for each state; {} for a measured value), \"reason\": one short sentence naming the evidence, \"confidence\": 0 to 1}. A fit " +
        "that rests on few frames or few flips gets a low confidence. Use \"unclear\" as the name of a field you can tell nothing " +
        "about (it is left out), never a placeholder; [] when nothing can be told."

    /** Claude's answer to [report], the objects of the JSON array it answers with. Blocking: call it off the main thread. */
    fun ask(key: String, report: String, system: String = SYSTEM, model: String = DEFAULT_MODEL): List<JSONObject> {
        val body = JSONObject().put("model", model).put("max_tokens", 16000).put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", report)))
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpsURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15_000
        c.readTimeout = 180_000
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.setRequestProperty("content-type", "application/json")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val ok = c.responseCode in 200..299
            val text = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (!ok) throw IOException(runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault("HTTP ${c.responseCode}"))
            val content = JSONObject(text).getJSONArray("content")
            val answer = (0 until content.length()).map { content.getJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.getString("text") }
            val start = answer.indexOf('[')
            val end = answer.lastIndexOf(']')
            if (start < 0 || end < start) throw IOException("no answer in the reply")
            val events = JSONArray(answer.substring(start, end + 1))
            return (0 until events.length()).map { events.getJSONObject(it) }
        } finally {
            c.disconnect()
        }
    }
}
