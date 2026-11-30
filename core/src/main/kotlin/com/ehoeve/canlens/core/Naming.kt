package com.ehoeve.canlens.core

import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Which service names Decode's events and fills in a message's bits. Claude stays the default, so a phone
 * already set up keeps talking to Anthropic until Grok is chosen in Settings.
 */
enum class NamingProvider(val label: String, val defaultModel: String) {
    CLAUDE("Claude", "claude-opus-5-5"),
    /**
     * xAI's flagship text model, recommended for chat and everything else that is not image, video or voice:
     * https://docs.x.ai/developers/models (also https://docs.x.ai/docs/models).
     */
    GROK("Grok", "grok-4.7"),
}

/** The HTTP of one [NamingProvider] call: URL, headers and a JSON body. */
data class NamingRequest(val url: String, val headers: Map<String, String>, val body: String)

/**
 * One service that can name events and fill in bits. The prompt is the same for both; only the request
 * and the reply's shape differ. [ask] is blocking: the app runs it off the main thread. Tests use
 * [request] and [read] on sample JSON, not the network.
 */
interface NamingClient {
    val provider: NamingProvider
    fun request(key: String, model: String, system: String, report: String): NamingRequest
    /** The JSON array in the model's reply; throws if the HTTP or the reply is no use. */
    fun read(ok: Boolean, body: String, code: Int): String
}

object ClaudeClient : NamingClient {
    override val provider = NamingProvider.CLAUDE

    override fun request(key: String, model: String, system: String, report: String) = NamingRequest(
        url = "https://api.anthropic.com/v1/messages",
        headers = mapOf(
            "x-api-key" to key,
            "anthropic-version" to "2023-06-01",
            "content-type" to "application/json",
        ),
        body = Json.obj(
            "model" to Json.str(model),
            "max_tokens" to Naming.MAX_TOKENS.toString(),
            "system" to Json.str(system),
            "messages" to Json.arr(Json.obj("role" to Json.str("user"), "content" to Json.str(report))),
        ),
    )

    override fun read(ok: Boolean, body: String, code: Int): String {
        if (!ok) throw IOException(Naming.httpError(body, code))
        return Naming.arrayIn(text(body))
    }

    /** The text parts of Anthropic's `content` list, joined. */
    fun text(body: String): String {
        val content = Json.parse(body).asObj?.get("content")?.asArr ?: return ""
        return content.mapNotNull { part ->
            val o = part.asObj ?: return@mapNotNull null
            if (o["type"]?.asStr == "text") o["text"]?.asStr else null
        }.joinToString("")
    }
}

/**
 * xAI's OpenAI-compatible Chat Completions API: POST https://api.x.ai/v1/chat/completions,
 * `Authorization: Bearer`, reply in `choices[0].message.content`
 * (https://docs.x.ai/developers/model-capabilities/legacy/chat-completions).
 * The newer Responses API is what the docs recommend for new work; this stays on Chat Completions
 * so the request and the reply stay a single JSON object, like Claude's.
 */
object GrokClient : NamingClient {
    override val provider = NamingProvider.GROK

    override fun request(key: String, model: String, system: String, report: String) = NamingRequest(
        url = "https://api.x.ai/v1/chat/completions",
        headers = mapOf(
            "Authorization" to "Bearer $key",
            "Content-Type" to "application/json",
        ),
        body = Json.obj(
            "model" to Json.str(model),
            "max_tokens" to Naming.MAX_TOKENS.toString(),
            "stream" to "false",
            "messages" to Json.arr(
                Json.obj("role" to Json.str("system"), "content" to Json.str(system)),
                Json.obj("role" to Json.str("user"), "content" to Json.str(report)),
            ),
        ),
    )

    override fun read(ok: Boolean, body: String, code: Int): String {
        if (!ok) throw IOException(Naming.httpError(body, code))
        return Naming.arrayIn(text(body))
    }

    /** `choices[0].message.content` as a string, or its text parts if the API sent an array. */
    fun text(body: String): String {
        val message = Json.parse(body).asObj?.get("choices")?.asArr?.firstOrNull()?.asObj?.get("message")?.asObj
            ?: return ""
        val content = message["content"]
        val text = when {
            content is Json.Str -> content.value
            content is Json.Arr -> content.items.mapNotNull { part ->
                val o = part.asObj ?: return@mapNotNull part.asStr
                if (o["type"]?.asStr == null || o["type"]?.asStr == "text") o["text"]?.asStr else null
            }.joinToString("")
            else -> ""
        }
        if (text.isNotEmpty()) return text
        // a refusal leaves content empty; surface it rather than "no answer in the reply"
        return message["refusal"]?.asStr.orEmpty()
    }
}

/** Shared prompts, timeouts and the HTTP call. */
object Naming {
    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 180_000
    const val MAX_TOKENS = 16_000

    /** Names Decode's events and what their fields mean. */
    const val EVENTS = "You help reverse-engineer the CAN messages of the user's car. Each event is a moment when some " +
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

    /** The layout and meaning of one message's bits that no DBC field covers. */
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

    fun client(provider: NamingProvider): NamingClient = when (provider) {
        NamingProvider.CLAUDE -> ClaudeClient
        NamingProvider.GROK -> GrokClient
    }

    /**
     * Asks [provider] and returns the JSON array it answered with. Blocking: call it off the main thread.
     * Not used by tests: they go through [NamingClient.request] and [NamingClient.read] only.
     */
    fun ask(provider: NamingProvider, key: String, report: String, system: String = EVENTS, model: String = provider.defaultModel): String {
        val req = client(provider).request(key, model, system, report)
        val c = URL(req.url).openConnection() as HttpsURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = CONNECT_TIMEOUT_MS
        c.readTimeout = READ_TIMEOUT_MS
        for ((name, value) in req.headers) c.setRequestProperty(name, value)
        try {
            c.outputStream.use { it.write(req.body.toByteArray()) }
            val ok = c.responseCode in 200..299
            val text = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return client(provider).read(ok, text, c.responseCode)
        } finally {
            c.disconnect()
        }
    }

    /** The first JSON array in [answer], which may be wrapped in prose or fences. */
    fun arrayIn(answer: String): String {
        val start = answer.indexOf('[')
        val end = answer.lastIndexOf(']')
        if (start < 0 || end < start) throw IOException("no answer in the reply")
        return answer.substring(start, end + 1)
    }

    /** Anthropic and OpenAI-style `{ "error": { "message": "..." } }`, or `{ "error": "..." }`. */
    fun httpError(body: String, code: Int): String = runCatching {
        val err = Json.parse(body).asObj?.get("error") ?: return@runCatching "HTTP $code"
        when (err) {
            is Json.Obj -> err["message"]?.asStr?.takeIf { it.isNotEmpty() } ?: "HTTP $code"
            is Json.Str -> err.value.ifEmpty { "HTTP $code" }
            else -> "HTTP $code"
        }
    }.getOrDefault("HTTP $code")
}
