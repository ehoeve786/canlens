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

    @Test fun bothProvidersShareTheSamePrompts() {
        assertEquals(Naming.EVENTS, ClaudeClient.request("k", "m", Naming.EVENTS, "r").let { bodySystem(it.body, NamingProvider.CLAUDE) })
        assertEquals(Naming.EVENTS, GrokClient.request("k", "m", Naming.EVENTS, "r").let { bodySystem(it.body, NamingProvider.GROK) })
        assertEquals(Naming.FILL, ClaudeClient.request("k", "m", Naming.FILL, "r").let { bodySystem(it.body, NamingProvider.CLAUDE) })
        assertEquals(Naming.FILL, GrokClient.request("k", "m", Naming.FILL, "r").let { bodySystem(it.body, NamingProvider.GROK) })
        assertEquals(NamingProvider.CLAUDE, Naming.client(NamingProvider.CLAUDE).provider)
        assertEquals(NamingProvider.GROK, Naming.client(NamingProvider.GROK).provider)
        assertEquals("grok-4.7", NamingProvider.GROK.defaultModel)
        assertEquals("claude-opus-5-5", NamingProvider.CLAUDE.defaultModel)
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
        // sample shape from https://docs.x.ai/developers/model-capabilities/legacy/chat-completions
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

    @Test fun aReplyWithNoArrayIsRefused() {
        try {
            ClaudeClient.read(true, """{"content":[{"type":"text","text":"I can't tell."}]}""", 200)
            fail("expected IOException")
        } catch (e: IOException) { assertEquals("no answer in the reply", e.message) }
        try {
            GrokClient.read(true, """{"choices":[{"message":{"role":"assistant","content":"sorry"}}]}""", 200)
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

    private fun bodySystem(body: String, provider: NamingProvider): String {
        val root = Json.parse(body).asObj!!
        return when (provider) {
            NamingProvider.CLAUDE -> root["system"]!!.asStr!!
            NamingProvider.GROK -> root["messages"]!!.asArr!![0].asObj!!["content"]!!.asStr!!
        }
    }
}
