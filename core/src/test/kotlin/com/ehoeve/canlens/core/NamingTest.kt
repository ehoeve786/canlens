package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class NamingTest {
    private val system = "Name the fields."
    private val report = "Event 1: F1 went 0 to 1.\nA \"quoted\" path and a backslash \\ here."

    @Test fun claudeRequestUsesTheMessagesApiAndTheSharedPrompt() {
        val req = ClaudeClient.request("sk-ant-test", "claude-opus-5-5", system, report)
        assertEquals("https://api.anthropic.com/v1/messages", req.url)
        assertEquals("sk-ant-test", req.headers["x-api-key"])
        assertEquals("2023-06-01", req.headers["anthropic-version"])
        assertEquals("application/json", req.headers["content-type"])
        val body = Json.parse(req.body).asObj!!
        assertEquals("claude-opus-5-5", body["model"]!!.asStr)
        assertEquals(16000.0, (body["max_tokens"] as Json.Num).value, 0.0)
        assertEquals(system, body["system"]!!.asStr)
        val message = body["messages"]!!.asArr!!.single().asObj!!
        assertEquals("user", message["role"]!!.asStr)
        assertEquals(report, message["content"]!!.asStr)
    }

    @Test fun grokRequestUsesChatCompletionsAndABearerToken() {
        val req = GrokClient.request("xai-test", "grok-4.7", system, report)
        assertEquals("https://api.x.ai/v1/chat/completions", req.url)
        assertEquals("Bearer xai-test", req.headers["Authorization"])
        assertEquals("application/json", req.headers["Content-Type"])
        val body = Json.parse(req.body).asObj!!
        assertEquals("grok-4.7", body["model"]!!.asStr)
        assertEquals(16000.0, (body["max_tokens"] as Json.Num).value, 0.0)
        assertEquals(false, (body["stream"] as Json.Bool).value)
        val messages = body["messages"]!!.asArr!!
        assertEquals("system", messages[0].asObj!!["role"]!!.asStr)
        assertEquals(system, messages[0].asObj!!["content"]!!.asStr)
        assertEquals("user", messages[1].asObj!!["role"]!!.asStr)
        assertEquals(report, messages[1].asObj!!["content"]!!.asStr)
    }

    @Test fun geminiRequestUsesGenerateContentAndApiKeyHeader() {
        val req = GeminiClient.request("AIza-test", "gemini-3.5-flash-lite", system, report)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
            req.url,
        )
        assertEquals("AIza-test", req.headers["x-goog-api-key"])
        assertEquals("application/json", req.headers["Content-Type"])
        val body = Json.parse(req.body).asObj!!
        assertEquals(system, body["system_instruction"]!!.asObj!!["parts"]!!.asArr!!.single().asObj!!["text"]!!.asStr)
        val user = body["contents"]!!.asArr!!.single().asObj!!
        assertEquals("user", user["role"]!!.asStr)
        assertEquals(report, user["parts"]!!.asArr!!.single().asObj!!["text"]!!.asStr)
        assertEquals(16000.0, (body["generationConfig"]!!.asObj!!["maxOutputTokens"] as Json.Num).value, 0.0)
    }

    @Test fun openRouterAndMistralUseSharedOpenAiCompat() {
        val or = OpenRouterClient.request("or-key", "openrouter/free", system, report)
        assertEquals("https://openrouter.ai/api/v1/chat/completions", or.url)
        assertEquals("Bearer or-key", or.headers["Authorization"])
        assertEquals("CANLens", or.headers["X-Title"])
        val mi = MistralClient.request("m-key", "mistral-small-latest", system, report)
        assertEquals("https://api.mistral.ai/v1/chat/completions", mi.url)
        assertEquals("Bearer m-key", mi.headers["Authorization"])
        val custom = CustomOpenAiClient.request("k", "llama-3.1", system, report, "https://api.groq.com/openai/v1")
        assertEquals("https://api.groq.com/openai/v1/chat/completions", custom.url)
        assertEquals(
            "https://example.com/v1/chat/completions",
            OpenAiCompatClient.chatCompletionsUrl("https://example.com/v1/chat/completions"),
        )
    }

    @Test fun bothProvidersShareTheSamePrompts() {
        assertEquals(Naming.EVENTS, ClaudeClient.request("k", "m", Naming.EVENTS, "r").let { bodySystem(it.body, NamingProvider.CLAUDE) })
        assertEquals(Naming.EVENTS, GrokClient.request("k", "m", Naming.EVENTS, "r").let { bodySystem(it.body, NamingProvider.GROK) })
        assertEquals(Naming.EVENTS, GeminiClient.request("k", "m", Naming.EVENTS, "r").let { bodySystem(it.body, NamingProvider.GEMINI) })
        assertEquals(Naming.FILL, OpenRouterClient.request("k", "m", Naming.FILL, "r").let { bodySystem(it.body, NamingProvider.OPENROUTER) })
        assertEquals(NamingProvider.CLAUDE, Naming.client(NamingProvider.CLAUDE).provider)
        assertEquals(NamingProvider.GROK, Naming.client(NamingProvider.GROK).provider)
        assertEquals(NamingProvider.GEMINI, Naming.client(NamingProvider.GEMINI).provider)
        assertEquals("grok-4.7", NamingProvider.GROK.defaultModel)
        assertEquals("claude-opus-5-5", NamingProvider.CLAUDE.defaultModel)
        assertEquals("gemini-3.5-flash-lite", NamingProvider.GEMINI.defaultModel)
        assertEquals("openrouter/free", NamingProvider.OPENROUTER.defaultModel)
        assertEquals("mistral-small-latest", NamingProvider.MISTRAL.defaultModel)
    }

    @Test fun claudeReadTakesTheTextPartsAndTheJsonArray() {
        val body = """
            {"id":"msg_1","type":"message","role":"assistant","content":[
              {"type":"thinking","text":"ignore this"},
              {"type":"text","text":"Here you go:\n"},
              {"type":"text","text":"[{\"event\":1,\"name\":\"plug in\",\"why\":\"charge port\",\"fields\":[]}]"}
            ]}
        """.trimIndent()
        assertEquals("""[{"event":1,"name":"plug in","why":"charge port","fields":[]}]""", ClaudeClient.read(true, body, 200))
    }

    @Test fun grokReadTakesChoicesMessageContent() {
        val body = """
            {"id":"0daf962f-a275-4a3c-839a-047854645532","object":"chat.completion","created":1739301120,
             "model":"grok-4.7","choices":[{"index":0,"message":{"role":"assistant",
             "content":"```json\n[{\"event\":2,\"name\":\"door open\",\"why\":\"door latch\",\"fields\":[]}]\n```","refusal":null},
             "finish_reason":"stop"}]}
        """.trimIndent()
        assertEquals("""[{"event":2,"name":"door open","why":"door latch","fields":[]}]""", GrokClient.read(true, body, 200))
    }

    @Test fun grokReadAcceptsContentAsTextParts() {
        val body = """{"choices":[{"message":{"role":"assistant","content":[
            {"type":"text","text":"[{}]"}]}}]}"""
        assertEquals("[{}]", GrokClient.read(true, body, 200))
    }

    @Test fun geminiReadTakesCandidateParts() {
        // shape from https://ai.google.dev/api/generate-content
        val body = """
            {"candidates":[{"content":{"role":"model","parts":[
              {"text":"Here:\n"},
              {"text":"[{\"event\":3,\"name\":\"brake\",\"why\":\"DI_brake\",\"fields\":[]}]"}
            ]},"finishReason":"STOP"}]}
        """.trimIndent()
        assertEquals("""[{"event":3,"name":"brake","why":"DI_brake","fields":[]}]""", GeminiClient.read(true, body, 200))
    }

    @Test fun openAiCompatErrorsMatchOpenRouterAndMistralShapes() {
        try {
            OpenAiCompatClient.read(false, """{"error":{"message":"Insufficient credits","code":402}}""", 402)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("Insufficient credits", e.message) }
        try {
            OpenAiCompatClient.read(false, """{"error":{"message":"Rate limit exceeded","type":"rate_limit_error"}}""", 429)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("Rate limit exceeded", e.message) }
        try {
            // Mistral-style
            OpenAiCompatClient.read(false, """{"object":"error","message":"Unauthorized","type":"authentication_error","code":401}""", 401)
            fail("expected")
        } catch (e: IOException) {
            // httpError looks at error object; this shape has message at top level — fall back to HTTP code unless we extend
            assertEquals("Unauthorized", e.message)
        }
    }

    @Test fun geminiHttpErrorsUseErrorMessage() {
        try {
            GeminiClient.read(
                false,
                """{"error":{"code":429,"message":"Resource exhausted","status":"RESOURCE_EXHAUSTED"}}""",
                429,
            )
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("Resource exhausted", e.message) }
    }

    @Test fun aReplyWithNoArrayIsRefused() {
        try {
            ClaudeClient.read(true, """{"content":[{"type":"text","text":"I can't tell."}]}""", 200)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("no answer in the reply", e.message) }
        try {
            GrokClient.read(true, """{"choices":[{"message":{"role":"assistant","content":"sorry"}}]}""", 200)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("no answer in the reply", e.message) }
        try {
            GeminiClient.read(true, """{"candidates":[{"content":{"parts":[{"text":"nope"}]}}]}""", 200)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("no answer in the reply", e.message) }
    }

    @Test fun httpErrorsUseTheErrorMessage() {
        try {
            ClaudeClient.read(false, """{"error":{"type":"invalid_request_error","message":"invalid x-api-key"}}""", 401)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("invalid x-api-key", e.message) }
        try {
            GrokClient.read(false, """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}""", 401)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("Incorrect API key provided", e.message) }
        try {
            GrokClient.read(false, """{"error":"overloaded"}""", 503)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("overloaded", e.message) }
        try {
            GrokClient.read(false, "not json", 502)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("HTTP 502", e.message) }
    }

    @Test fun jsonEscapesQuotesAndControlsInTheBody() {
        val awkward = "line\n\"quote\" and \\ and \u0001"
        val body = Json.parse(GrokClient.request("k", "m", awkward, awkward).body).asObj!!
        assertEquals(awkward, body["messages"]!!.asArr!![0].asObj!!["content"]!!.asStr)
        assertEquals(awkward, body["messages"]!!.asArr!![1].asObj!!["content"]!!.asStr)
        assertFalse(GrokClient.request("k", "m", awkward, awkward).body.contains(awkward))
        assertTrue(GrokClient.request("k", "m", awkward, awkward).body.contains("\\n"))
        assertTrue(GrokClient.request("k", "m", awkward, awkward).body.contains("\\u0001"))
    }

    @Test fun classifyFailureMapsQuotaAndAuth() {
        assertEquals(NamingFailKind.RATE, Naming.classifyFailure(429, """{"error":{"status":"RESOURCE_EXHAUSTED","message":"x"}}"""))
        assertEquals(NamingFailKind.CREDITS, Naming.classifyFailure(402, """{"error":{"message":"Insufficient credits"}}"""))
        assertEquals(NamingFailKind.AUTH, Naming.classifyFailure(401, """{"error":{"message":"invalid key"}}"""))
        assertEquals(NamingFailKind.CREDITS, Naming.classifyFailure(403, """{"error":{"message":"quota exceeded"}}"""))
        assertEquals(NamingFailKind.AUTH, Naming.classifyFailure(403, """{"error":{"message":"forbidden"}}"""))
        assertEquals(NamingFailKind.FATAL, Naming.classifyFailure(400, """{"error":{"message":"bad request"}}"""))
        assertEquals(NamingFailKind.CREDITS, Naming.classifyFailure(400, """{"error":{"message":"Insufficient credits"}}"""))
        assertEquals(NamingFailKind.TRANSIENT, Naming.classifyFailure(503, "nope"))
        assertEquals(NamingFailKind.TRANSIENT, Naming.classifyFailure(-1, "", IOException("timeout")))
        assertEquals(60_000L, Naming.retryAfterMs("60"))
        assertEquals(null, Naming.retryAfterMs("Wed, 01 Jan 2020"))
    }

    @Test fun askChainFallsThroughOnRateLimitAndReportsSkips() {
        val a = NamingCredential(NamingEndpoint("a", NamingProvider.GEMINI, "gemini-3.5-flash-lite"), "k1")
        val b = NamingCredential(NamingEndpoint("b", NamingProvider.OPENROUTER, "openrouter/free"), "k2")
        val calls = ArrayList<String>()
        val (outcome, cool) = Naming.askChain(listOf(a, b), system, report, nowMs = 1_000L, cooldowns = emptyMap()) { cred ->
            calls += cred.endpoint.id
            if (cred.endpoint.id == "a") NamingCallResult.Err(NamingFailKind.RATE, "Resource exhausted", retryAfterMs = 30_000L)
            else NamingCallResult.Ok("""[{"event":1}]""")
        }
        assertEquals(listOf("a", "b"), calls)
        assertEquals("b", outcome.winner.id)
        assertEquals("""[{"event":1}]""", outcome.array)
        assertEquals(31_000L, cool["a"])
        assertTrue(outcome.statusNote().contains("Gemini"))
        assertTrue(outcome.statusNote().contains("Resource exhausted"))
    }

    @Test fun askChainSkipsCooldownAndStopsOnFatal() {
        val a = NamingCredential(NamingEndpoint("a", NamingProvider.MISTRAL), "k1")
        val b = NamingCredential(NamingEndpoint("b", NamingProvider.GROK), "k2")
        val c = NamingCredential(NamingEndpoint("c", NamingProvider.CLAUDE), "k3")
        val calls = ArrayList<String>()
        try {
            Naming.askChain(
                listOf(a, b, c), system, report, nowMs = 50L,
                cooldowns = mapOf("a" to 100L),
            ) { cred ->
                calls += cred.endpoint.id
                NamingCallResult.Err(NamingFailKind.FATAL, "bad request")
            }
            fail("expected")
        } catch (e: IOException) { assertEquals("bad request", e.message) }
        assertEquals(listOf("b"), calls) // a cooling; fatal on b stops before c
    }

    @Test fun askChainSkipsBadKeyAndMarksUntilRestart() {
        val a = NamingCredential(NamingEndpoint("a", NamingProvider.GEMINI), "bad")
        val b = NamingCredential(NamingEndpoint("b", NamingProvider.OPENROUTER), "ok")
        val (outcome, cool) = Naming.askChain(listOf(a, b), system, report, nowMs = 10L, cooldowns = emptyMap()) { cred ->
            if (cred.endpoint.id == "a") NamingCallResult.Err(NamingFailKind.AUTH, "invalid key")
            else NamingCallResult.Ok("[]")
        }
        assertEquals("b", outcome.winner.id)
        assertEquals(10L + Naming.UNTIL_RESTART_MS, cool["a"])
    }

    @Test fun askChainSkipsCreditsUntilRestart() {
        val a = NamingCredential(NamingEndpoint("a", NamingProvider.OPENROUTER), "k")
        val b = NamingCredential(NamingEndpoint("b", NamingProvider.MISTRAL), "k")
        val (_, cool) = Naming.askChain(listOf(a, b), system, report, nowMs = 5L, cooldowns = emptyMap()) { cred ->
            if (cred.endpoint.id == "a") NamingCallResult.Err(NamingFailKind.CREDITS, "Insufficient credits")
            else NamingCallResult.Ok("[{}]")
        }
        assertEquals(5L + Naming.UNTIL_RESTART_MS, cool["a"])
    }

    @Test fun chainCodecRoundTrips() {
        val entries = listOf(
            NamingEndpoint("1", NamingProvider.GEMINI, "gemini-3.5-flash-lite"),
            NamingEndpoint("2", NamingProvider.CUSTOM, "llama", "https://api.groq.com/openai/v1"),
        )
        assertEquals(entries, Naming.decodeChain(Naming.encodeChain(entries)))
        assertEquals(emptyList<NamingEndpoint>(), Naming.decodeChain(""))
    }

    private fun bodySystem(body: String, provider: NamingProvider): String {
        val root = Json.parse(body).asObj!!
        return when (provider) {
            NamingProvider.CLAUDE -> root["system"]!!.asStr!!
            NamingProvider.GEMINI -> root["system_instruction"]!!.asObj!!["parts"]!!.asArr!!.single().asObj!!["text"]!!.asStr!!
            else -> root["messages"]!!.asArr!![0].asObj!!["content"]!!.asStr!!
        }
    }
}
