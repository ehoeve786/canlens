package com.ehoeve.canlens.core

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Services that can name Decode's events and fill in a message's bits.
 * Defaults are the cheap/capable IDs from each provider's current docs (see README).
 */
enum class NamingProvider(
    val label: String,
    val defaultModel: String,
    /** OpenAI-compatible base URL ending before `/chat/completions`; blank for Claude/Gemini native. */
    val defaultBaseUrl: String = "",
) {
    CLAUDE("Claude", "claude-opus-5-5"),
    /** https://docs.x.ai/developers/models */
    GROK("Grok", "grok-4.7", "https://api.x.ai/v1"),
    /**
     * Native generateContent. Default: gemini-3.5-flash-lite (recommended for new projects;
     * https://ai.google.dev/gemini-api/docs/models/gemini-3.5-flash-lite).
     */
    GEMINI("Gemini", "gemini-3.5-flash-lite"),
    /**
     * Free Models Router: https://openrouter.ai/openrouter/free
     * (`:free` variants: https://openrouter.ai/docs/guides/routing/model-variants/free).
     */
    OPENROUTER("OpenRouter", "openrouter/free", "https://openrouter.ai/api/v1"),
    /** https://docs.mistral.ai/models/mistral-small-4-0-26-03 — alias mistral-small-latest */
    MISTRAL("Mistral", "mistral-small-latest", "https://api.mistral.ai/v1"),
    /** User-supplied OpenAI-compatible base (Groq, DeepSeek, Cerebras, …). */
    CUSTOM("Custom", "", ""),
}

/** One slot in the ordered fallback chain (key stored separately as `namingKey:<id>`). */
data class NamingEndpoint(
    val id: String,
    val provider: NamingProvider,
    val model: String = "",
    val baseUrl: String = "",
) {
    fun resolvedModel(): String = model.trim().ifBlank { provider.defaultModel }
    fun resolvedBaseUrl(): String = baseUrl.trim().ifBlank { provider.defaultBaseUrl }
    fun displayLabel(): String {
        val m = resolvedModel()
        return if (m.isEmpty()) provider.label else "${provider.label} ($m)"
    }
}

data class NamingCredential(val endpoint: NamingEndpoint, val key: String)

/** The HTTP of one naming call: URL, headers and a JSON body. */
data class NamingRequest(val url: String, val headers: Map<String, String>, val body: String)

/** Why a chain entry failed (or should be skipped next). */
enum class NamingFailKind {
    /** HTTP 429 / Gemini RESOURCE_EXHAUSTED — short cooldown. */
    RATE,
    /** HTTP 402 / credit or quota exhausted — cool until process restart. */
    CREDITS,
    /** Bad or forbidden key — skip this entry until restart. */
    AUTH,
    /** 5xx, timeouts, network — brief cooldown. */
    TRANSIENT,
    /** Bad request that would fail on every provider — stop the chain. */
    FATAL,
}

sealed class NamingCallResult {
    data class Ok(val array: String) : NamingCallResult()
    data class Err(val kind: NamingFailKind, val message: String, val retryAfterMs: Long? = null) : NamingCallResult()
}

data class NamingAttempt(
    val endpoint: NamingEndpoint,
    /** Skipped because of an earlier cooldown. */
    val skipped: Boolean,
    val detail: String,
)

data class NamingOutcome(
    val array: String,
    val winner: NamingEndpoint,
    val attempts: List<NamingAttempt>,
) {
    /** Status line: which entry answered, and why others were skipped. */
    fun statusNote(): String {
        val others = attempts.filter { it.endpoint.id != winner.id && it.detail.isNotEmpty() }
        if (others.isEmpty()) return winner.displayLabel()
        return winner.displayLabel() + " (skipped " + others.joinToString("; ") {
            "${it.endpoint.displayLabel()}: ${it.detail}"
        } + ")"
    }
}

/** The HTTP of one [NamingProvider] call shape. Tests use [request]/[read] on sample JSON. */
interface NamingClient {
    val provider: NamingProvider
    fun request(key: String, model: String, system: String, report: String, baseUrl: String = ""): NamingRequest
    fun read(ok: Boolean, body: String, code: Int): String
}

object ClaudeClient : NamingClient {
    override val provider = NamingProvider.CLAUDE

    override fun request(key: String, model: String, system: String, report: String, baseUrl: String) = NamingRequest(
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

    fun text(body: String): String {
        val content = Json.parse(body).asObj?.get("content")?.asArr ?: return ""
        return content.mapNotNull { part ->
            val o = part.asObj ?: return@mapNotNull null
            if (o["type"]?.asStr == "text") o["text"]?.asStr else null
        }.joinToString("")
    }
}

/**
 * Gemini native generateContent
 * (https://ai.google.dev/api/generate-content — `x-goog-api-key`, models/{id}:generateContent).
 */
object GeminiClient : NamingClient {
    override val provider = NamingProvider.GEMINI

    override fun request(key: String, model: String, system: String, report: String, baseUrl: String): NamingRequest {
        val id = model.trim().ifBlank { provider.defaultModel }
        return NamingRequest(
            url = "https://generativelanguage.googleapis.com/v1beta/models/$id:generateContent",
            headers = mapOf(
                "x-goog-api-key" to key,
                "Content-Type" to "application/json",
            ),
            body = Json.obj(
                "system_instruction" to Json.obj(
                    "parts" to Json.arr(Json.obj("text" to Json.str(system))),
                ),
                "contents" to Json.arr(
                    Json.obj(
                        "role" to Json.str("user"),
                        "parts" to Json.arr(Json.obj("text" to Json.str(report))),
                    ),
                ),
                "generationConfig" to Json.obj("maxOutputTokens" to Naming.MAX_TOKENS.toString()),
            ),
        )
    }

    override fun read(ok: Boolean, body: String, code: Int): String {
        if (!ok) throw IOException(Naming.httpError(body, code))
        return Naming.arrayIn(text(body))
    }

    /** Concatenate `candidates[0].content.parts[].text`. */
    fun text(body: String): String {
        val parts = Json.parse(body).asObj
            ?.get("candidates")?.asArr?.firstOrNull()?.asObj
            ?.get("content")?.asObj?.get("parts")?.asArr
            ?: return ""
        return parts.mapNotNull { it.asObj?.get("text")?.asStr }.joinToString("")
    }
}

/**
 * Shared OpenAI-compatible Chat Completions client for Grok, OpenRouter, Mistral and Custom
 * (`POST …/chat/completions`, Bearer, `choices[0].message.content`).
 */
object OpenAiCompatClient {
    fun chatCompletionsUrl(baseUrl: String): String {
        val b = baseUrl.trim().trimEnd('/')
        require(b.isNotEmpty()) { "base URL is blank" }
        return if (b.endsWith("/chat/completions")) b else "$b/chat/completions"
    }

    fun request(
        baseUrl: String,
        key: String,
        model: String,
        system: String,
        report: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): NamingRequest {
        val headers = LinkedHashMap<String, String>()
        headers["Authorization"] = "Bearer $key"
        headers["Content-Type"] = "application/json"
        headers.putAll(extraHeaders)
        return NamingRequest(
            url = chatCompletionsUrl(baseUrl),
            headers = headers,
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
    }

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
        return message["refusal"]?.asStr.orEmpty()
    }

    fun read(ok: Boolean, body: String, code: Int): String {
        if (!ok) throw IOException(Naming.httpError(body, code))
        return Naming.arrayIn(text(body))
    }
}

object GrokClient : NamingClient {
    override val provider = NamingProvider.GROK
    override fun request(key: String, model: String, system: String, report: String, baseUrl: String) =
        OpenAiCompatClient.request(baseUrl.ifBlank { provider.defaultBaseUrl }, key, model, system, report)
    override fun read(ok: Boolean, body: String, code: Int) = OpenAiCompatClient.read(ok, body, code)
    fun text(body: String) = OpenAiCompatClient.text(body)
}

object OpenRouterClient : NamingClient {
    override val provider = NamingProvider.OPENROUTER
    override fun request(key: String, model: String, system: String, report: String, baseUrl: String) =
        OpenAiCompatClient.request(
            baseUrl.ifBlank { provider.defaultBaseUrl }, key, model, system, report,
            // Optional ranking headers from https://openrouter.ai/docs
            extraHeaders = mapOf("HTTP-Referer" to "https://github.com/ehoeve786/canlens", "X-Title" to "CANLens"),
        )
    override fun read(ok: Boolean, body: String, code: Int) = OpenAiCompatClient.read(ok, body, code)
}

object MistralClient : NamingClient {
    override val provider = NamingProvider.MISTRAL
    override fun request(key: String, model: String, system: String, report: String, baseUrl: String) =
        OpenAiCompatClient.request(baseUrl.ifBlank { provider.defaultBaseUrl }, key, model, system, report)
    override fun read(ok: Boolean, body: String, code: Int) = OpenAiCompatClient.read(ok, body, code)
}

object CustomOpenAiClient : NamingClient {
    override val provider = NamingProvider.CUSTOM
    override fun request(key: String, model: String, system: String, report: String, baseUrl: String) =
        OpenAiCompatClient.request(baseUrl, key, model, system, report)
    override fun read(ok: Boolean, body: String, code: Int) = OpenAiCompatClient.read(ok, body, code)
}

/** Shared prompts, timeouts, HTTP, error classification and the ordered fallback chain. */
object Naming {
    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 180_000
    const val MAX_TOKENS = 16_000
    const val RATE_COOLDOWN_MS = 60_000L
    const val TRANSIENT_COOLDOWN_MS = 15_000L
    /** Cooldown "until restart": larger than any session. */
    const val UNTIL_RESTART_MS = Long.MAX_VALUE / 4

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
        NamingProvider.GEMINI -> GeminiClient
        NamingProvider.OPENROUTER -> OpenRouterClient
        NamingProvider.MISTRAL -> MistralClient
        NamingProvider.CUSTOM -> CustomOpenAiClient
    }

    /**
     * Asks one [provider] and returns the JSON array. Blocking. Prefer [askChain] when several keys are configured.
     */
    fun ask(
        provider: NamingProvider,
        key: String,
        report: String,
        system: String = EVENTS,
        model: String = provider.defaultModel,
        baseUrl: String = "",
    ): String {
        val result = httpCall(NamingCredential(NamingEndpoint("one", provider, model, baseUrl), key), system, report)
        return when (result) {
            is NamingCallResult.Ok -> result.array
            is NamingCallResult.Err -> throw IOException(result.message)
        }
    }

    /**
     * Walks [entries] in order. Skips ids still cooling down in [cooldowns] (id → available-at epoch ms).
     * On rate/credits/auth/transient errors, marks a cooldown and tries the next entry.
     * On [NamingFailKind.FATAL], stops without trying further.
     * Pure aside from [call]: unit tests pass fake clients.
     */
    fun askChain(
        entries: List<NamingCredential>,
        system: String,
        report: String,
        nowMs: Long,
        cooldowns: Map<String, Long>,
        invoke: (NamingCredential) -> NamingCallResult = { httpCall(it, system, report) },
    ): Pair<NamingOutcome, Map<String, Long>> {
        require(entries.isNotEmpty()) { "no naming entries" }
        val nextCool = cooldowns.toMutableMap()
        val attempts = ArrayList<NamingAttempt>()
        var lastErr: NamingCallResult.Err? = null
        for (cred in entries) {
            if (cred.key.isBlank()) {
                attempts += NamingAttempt(cred.endpoint, skipped = true, detail = "no key")
                continue
            }
            if (cred.endpoint.provider == NamingProvider.CUSTOM && cred.endpoint.resolvedBaseUrl().isBlank()) {
                attempts += NamingAttempt(cred.endpoint, skipped = true, detail = "no base URL")
                continue
            }
            if (cred.endpoint.provider != NamingProvider.CLAUDE && cred.endpoint.provider != NamingProvider.GEMINI &&
                cred.endpoint.provider != NamingProvider.CUSTOM && cred.endpoint.resolvedBaseUrl().isBlank()
            ) {
                attempts += NamingAttempt(cred.endpoint, skipped = true, detail = "no base URL")
                continue
            }
            if (cred.resolvedModelMissing()) {
                attempts += NamingAttempt(cred.endpoint, skipped = true, detail = "no model")
                continue
            }
            val availableAt = nextCool[cred.endpoint.id] ?: 0L
            if (availableAt > nowMs) {
                attempts += NamingAttempt(cred.endpoint, skipped = true, detail = "cooling down")
                continue
            }
            when (val result = invoke(cred)) {
                is NamingCallResult.Ok -> {
                    attempts += NamingAttempt(cred.endpoint, skipped = false, detail = "ok")
                    return NamingOutcome(result.array, cred.endpoint, attempts) to nextCool
                }
                is NamingCallResult.Err -> {
                    lastErr = result
                    val until = nowMs + (result.retryAfterMs ?: defaultCooldownMs(result.kind))
                    if (result.kind != NamingFailKind.FATAL) nextCool[cred.endpoint.id] = until
                    attempts += NamingAttempt(cred.endpoint, skipped = false, detail = result.message)
                    if (result.kind == NamingFailKind.FATAL) break
                }
            }
        }
        val msg = lastErr?.message ?: attempts.lastOrNull()?.detail ?: "no naming entry worked"
        throw IOException(msg)
    }

    private fun NamingCredential.resolvedModelMissing(): Boolean =
        endpoint.resolvedModel().isEmpty()

    fun defaultCooldownMs(kind: NamingFailKind): Long = when (kind) {
        NamingFailKind.RATE -> RATE_COOLDOWN_MS
        NamingFailKind.CREDITS, NamingFailKind.AUTH -> UNTIL_RESTART_MS
        NamingFailKind.TRANSIENT -> TRANSIENT_COOLDOWN_MS
        NamingFailKind.FATAL -> 0L
    }

    /**
     * Classifies an HTTP failure (or a thrown network error) for the chain.
     * 400-type bad requests are [NamingFailKind.FATAL] (stop). 401 skips this key.
     * 429 / RESOURCE_EXHAUSTED / quota → rate or credits.
     */
    fun classifyFailure(code: Int, body: String, error: Throwable? = null): NamingFailKind {
        if (error != null) {
            if (error is SocketTimeoutException) return NamingFailKind.TRANSIENT
            if (error is IOException) return NamingFailKind.TRANSIENT
        }
        val lower = body.lowercase()
        val status = runCatching {
            Json.parse(body).asObj?.get("error")?.asObj?.get("status")?.asStr.orEmpty()
        }.getOrDefault("")
        when (code) {
            429 -> return NamingFailKind.RATE
            402 -> return NamingFailKind.CREDITS
            401 -> return NamingFailKind.AUTH
            403 -> {
                return if (looksLikeQuota(lower, status)) NamingFailKind.CREDITS else NamingFailKind.AUTH
            }
            in 500..599 -> return NamingFailKind.TRANSIENT
            400 -> {
                // OpenRouter sometimes uses 400 for credit issues; prefer credits when the body says so
                if (looksLikeQuota(lower, status)) return NamingFailKind.CREDITS
                return NamingFailKind.FATAL
            }
        }
        if (status.equals("RESOURCE_EXHAUSTED", ignoreCase = true) || looksLikeQuota(lower, status)) {
            return if (code == 429) NamingFailKind.RATE else NamingFailKind.CREDITS
        }
        if (code in 200..299) return NamingFailKind.FATAL
        return NamingFailKind.TRANSIENT
    }

    private fun looksLikeQuota(lower: String, status: String): Boolean {
        if (status.equals("RESOURCE_EXHAUSTED", ignoreCase = true)) return true
        return listOf(
            "resource_exhausted", "quota", "rate limit", "rate_limit", "insufficient credit",
            "insufficient credits", "credit", "billing", "exceeded", "exhaust",
        ).any { it in lower }
    }

    /** Parses Retry-After as seconds (or HTTP-date ignored → null). */
    fun retryAfterMs(header: String?): Long? {
        val raw = header?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val seconds = raw.toLongOrNull() ?: return null
        return (seconds.coerceAtLeast(1L) * 1000L).coerceAtMost(3_600_000L)
    }

    fun httpCall(cred: NamingCredential, system: String, report: String): NamingCallResult {
        val provider = cred.endpoint.provider
        val model = cred.endpoint.resolvedModel()
        val base = cred.endpoint.resolvedBaseUrl()
        val req = try {
            client(provider).request(cred.key, model, system, report, base)
        } catch (e: Exception) {
            return NamingCallResult.Err(NamingFailKind.FATAL, e.message ?: e.javaClass.simpleName)
        }
        return try {
            val c = URL(req.url).openConnection() as HttpsURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = CONNECT_TIMEOUT_MS
            c.readTimeout = READ_TIMEOUT_MS
            for ((name, value) in req.headers) c.setRequestProperty(name, value)
            try {
                c.outputStream.use { it.write(req.body.toByteArray()) }
                val code = c.responseCode
                val ok = code in 200..299
                val text = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (ok) {
                    NamingCallResult.Ok(client(provider).read(true, text, code))
                } else {
                    val kind = classifyFailure(code, text)
                    val msg = runCatching { client(provider).read(false, text, code); "HTTP $code" }
                        .exceptionOrNull()?.message ?: httpError(text, code)
                    NamingCallResult.Err(kind, msg, retryAfterMs(c.getHeaderField("Retry-After")))
                }
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            val kind = classifyFailure(-1, "", e)
            NamingCallResult.Err(kind, e.message ?: e.javaClass.simpleName)
        }
    }

    fun arrayIn(answer: String): String {
        val start = answer.indexOf('[')
        val end = answer.lastIndexOf(']')
        if (start < 0 || end < start) throw IOException("no answer in the reply")
        return answer.substring(start, end + 1)
    }

    /** Anthropic / OpenAI / Gemini `{ "error": { "message": "..." } }`, `{ "error": "..." }`, or Mistral top-level `message`. */
    fun httpError(body: String, code: Int): String = runCatching {
        val root = Json.parse(body).asObj ?: return@runCatching "HTTP $code"
        val err = root["error"]
        when (err) {
            is Json.Obj -> err["message"]?.asStr?.takeIf { it.isNotEmpty() } ?: "HTTP $code"
            is Json.Str -> err.value.ifEmpty { "HTTP $code" }
            null -> root["message"]?.asStr?.takeIf { it.isNotEmpty() } ?: "HTTP $code"
            else -> "HTTP $code"
        }
    }.getOrDefault("HTTP $code")

    /** Serialize the chain for SharedPreferences (no keys). */
    fun encodeChain(entries: List<NamingEndpoint>): String =
        Json.arr(*entries.map { e ->
            Json.obj(
                "id" to Json.str(e.id),
                "provider" to Json.str(e.provider.name),
                "model" to Json.str(e.model),
                "baseUrl" to Json.str(e.baseUrl),
            )
        }.toTypedArray())

    fun decodeChain(json: String): List<NamingEndpoint> {
        if (json.isBlank()) return emptyList()
        val arr = Json.parse(json).asArr ?: return emptyList()
        return arr.mapNotNull { item ->
            val o = item.asObj ?: return@mapNotNull null
            val id = o["id"]?.asStr?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val provider = o["provider"]?.asStr?.let { runCatching { NamingProvider.valueOf(it) }.getOrNull() }
                ?: return@mapNotNull null
            NamingEndpoint(id, provider, o["model"]?.asStr.orEmpty(), o["baseUrl"]?.asStr.orEmpty())
        }
    }
}
