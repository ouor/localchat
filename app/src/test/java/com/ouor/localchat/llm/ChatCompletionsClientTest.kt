package com.ouor.localchat.llm

import com.ouor.localchat.core.AppJson
import com.ouor.localchat.core.model.ReasoningWire
import com.ouor.localchat.core.model.Usage
import com.ouor.localchat.llm.wire.ChatRequest
import com.ouor.localchat.llm.wire.Thinking
import com.ouor.localchat.llm.wire.WireMessage
import com.ouor.localchat.llm.wire.withReasoning
import com.ouor.localchat.testing.FakeOpenAiServer
import com.ouor.localchat.testing.Scenario
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ChatCompletionsClientTest {

    private val server = FakeOpenAiServer()
    private val client = ChatCompletionsClient(OkHttpClient(), AppJson)
    private val request = ChatRequest("fake-model", listOf(WireMessage("user", JsonPrimitive("hi"))))

    private fun target(maxRetries: Int = 5, key: String? = "test-key") = LlmTarget(server.baseUrl, key, maxRetries, allowHttp = true)

    private suspend fun run(target: LlmTarget = target()) = client.stream(target, request).toList()

    private fun List<LlmEvent>.text() = filterIsInstance<LlmEvent.TextDelta>().joinToString("") { it.text }

    @After
    fun close() = server.close()

    @Test
    fun `replays the recorded DeepSeek stream`() = runTest {
        server.enqueue(Scenario.raw(javaClass.getResource("/fixtures/deepseek-flash-reasoning-toolcall.sse")!!.readText()))
        val events = run()

        val reasoning = events.filterIsInstance<LlmEvent.ReasoningDelta>()
        assertEquals("The user wants weather in Seoul. Simple tool call.", reasoning.joinToString("") { it.text })
        assertTrue(reasoning.all { it.field == "reasoning_content" })
        assertEquals(
            LlmEvent.ToolCallsReady(listOf(ToolCallRequest("call_00_m57pFh6rcE9L2yXG07un7749", "get_weather", """{"city": "Seoul"}"""))),
            events[events.size - 2],
        )
        assertEquals(LlmEvent.Finished("tool_calls", Usage(295, 51, 0)), events.last())

        val sent = server.takeRequest()
        assertEquals("Bearer test-key", sent.headers["Authorization"])
        val body = AppJson.parseToJsonElement(sent.body!!.utf8()).jsonObject
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("""{"include_usage":true}""", body["stream_options"].toString())
        assertFalse("max_tokens is never sent", "max_tokens" in body)
    }

    @Test
    fun `text stream ends with exactly one Finished`() = runTest {
        server.enqueue(Scenario.text("Hel").text("lo"))
        val events = run(target(key = null))
        assertEquals("Hello", events.text())
        assertEquals(LlmEvent.Finished("stop", Usage(10, 5)), events.last())
        assertEquals(1, events.count { it is LlmEvent.Finished || it is LlmEvent.Failed })
        assertEquals(null, server.takeRequest().headers["Authorization"])
    }

    @Test
    fun `finish without DONE is a normal end`() = runTest {
        server.enqueue(Scenario.raw("""data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""" + "\n\n"))
        assertEquals(listOf(LlmEvent.TextDelta("ok"), LlmEvent.Finished("stop", null)), run())
    }

    @Test
    fun `drop after content fails as partial network error without retry`() = runTest {
        server.enqueue(Scenario.text("a").text("b").text("c").dropAfter(2), Scenario.text("never"))
        val events = run()
        assertEquals("ab", events.text())
        assertEquals(LlmEvent.Failed(LlmError.Network, partial = true), events.last())
        assertTrue(events.none { it is LlmEvent.Retrying })
    }

    @Test
    fun `drop before content is retried`() = runTest {
        server.enqueue(Scenario.text("x").dropAfter(0), Scenario.text("ok"))
        val events = run()
        assertTrue(events.first() is LlmEvent.Retrying)
        assertEquals("ok", events.text())
        assertTrue(events.last() is LlmEvent.Finished)
    }

    @Test
    fun `content_filter finishes without being an empty reply`() = runTest {
        server.enqueue(Scenario.text("").finish("content_filter"))
        assertEquals(listOf(LlmEvent.Finished("content_filter", Usage(10, 5))), run())
    }

    @Test
    fun `empty reply is retried, then reported`() = runTest {
        server.enqueue(Scenario.text(""), Scenario.text(""))
        val events = run(target(maxRetries = 1))
        assertEquals(LlmEvent.Retrying(1, 1, events.filterIsInstance<LlmEvent.Retrying>().single().delayMs), events.first())
        assertEquals(LlmEvent.Failed(LlmError.EmptyResponse, partial = false), events.last())
    }

    @Test
    fun `429 waits for Retry-After then succeeds`() = runTest {
        server.enqueue(Scenario.http(429, retryAfter = 1), Scenario.text("ok"))
        val events = run()
        assertEquals(LlmEvent.Retrying(1, 5, 1000), events.first())
        assertEquals("ok", events.text())
    }

    @Test
    fun `5xx is retried maxRetries times`() = runTest {
        server.enqueue(Scenario.http(503), Scenario.http(502), Scenario.http(500))
        val events = run(target(maxRetries = 2))
        assertEquals(listOf(1, 2), events.filterIsInstance<LlmEvent.Retrying>().map { it.attempt })
        val failed = events.last() as LlmEvent.Failed
        assertEquals(LlmError.ServerBusy(500, "fake error 500"), failed.error)
        assertFalse(failed.partial)
    }

    @Test
    fun `401 and 402 are not retried`() = runTest {
        server.enqueue(Scenario.http(401), Scenario.http(402))
        assertEquals(listOf(LlmEvent.Failed(LlmError.Auth(401, "fake error 401"), false)), run())
        assertEquals(listOf(LlmEvent.Failed(LlmError.Balance(402, "fake error 402"), false)), run())
    }

    @Test
    fun `401 without a key reads as no key, with a key as rejected (FB2 QA O3)`() = runTest {
        server.enqueue(Scenario.http(401), Scenario.http(401))
        val noKey = (run(target(key = null)).single() as LlmEvent.Failed).error
        assertEquals(com.ouor.localchat.core.model.ChatErrorKind.NO_KEY, noKey.toChatError().kind)
        val rejected = (run(target(key = "test-key")).single() as LlmEvent.Failed).error
        assertEquals(com.ouor.localchat.core.model.ChatErrorKind.AUTH, rejected.toChatError().kind)
        MockWebServer().apply { start() }.use { mock ->
            mock.enqueue(MockResponse.Builder().code(401).body("""{"error":{"message":"no key"}}""").build())
            val t = LlmTarget(mock.url("/v1").toString(), null, 0, allowHttp = true)
            try { client.listModels(t); fail() } catch (e: LlmException) {
                assertEquals(com.ouor.localchat.core.model.ChatErrorKind.NO_KEY, e.error.toChatError().kind)
            }
        }
    }

    @Test
    fun `R7 retries once without a field the server rejected`() = runTest {
        server.enqueue(
            Scenario.http(400, message = "Unrecognized key(s) in object: 'stream_options'"),
            Scenario.text("ok"),
        )
        assertEquals("ok", run().text())
        server.takeRequest()
        val retried = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertFalse("stream_options" in retried)
    }

    @Test
    fun `R7 a rejected tool_choice is retried once without it and without the tools`() = runTest {
        // FB3 QA M1 review: tool_choice "none" rides on tools listed only for the history.
        server.enqueue(Scenario.http(400, message = "Unrecognized key(s) in object: 'tool_choice'"), Scenario.text("ok"))
        val tool = com.ouor.localchat.llm.wire.WireTool(com.ouor.localchat.llm.wire.WireFunction("click", "d", kotlinx.serialization.json.JsonObject(emptyMap())))
        val events = client.stream(target(), request.copy(tools = listOf(tool), toolChoice = "none")).toList()
        assertEquals("ok", events.text())
        assertEquals("none", AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject["tool_choice"]!!.jsonPrimitive.content)
        val retried = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertFalse("tool_choice" in retried)
        assertFalse("tools" in retried)
    }

    @Test
    fun `a reply of tool-call markup only is an empty reply`() = runTest {
        // FB3 QA M1 review: the filter left nothing to show, so it must not finish as an empty DONE.
        server.enqueue(Scenario.text("<｜DSML｜function_calls><｜DSML｜invoke name=\"click\"></｜DSML｜invoke></｜DSML｜function_calls>"))
        val last = run(target(maxRetries = 0)).last()
        assertTrue(last.toString(), last is LlmEvent.Failed && last.error == LlmError.EmptyResponse)
    }

    @Test
    fun `FB-6 max_tokens is serialized only when set`() {
        fun json(r: ChatRequest) = AppJson.parseToJsonElement(AppJson.encodeToString(ChatRequest.serializer(), r)).jsonObject
        assertFalse("max_tokens" in json(request))
        assertEquals("2048", json(request.copy(maxTokens = 2048))["max_tokens"]!!.jsonPrimitive.content)
    }

    @Test
    fun `FB-6 R7 retries once without a rejected max_tokens`() = runTest {
        server.enqueue(Scenario.http(400, message = "Unsupported parameter: 'max_tokens'"), Scenario.text("ok"))
        assertEquals("ok", client.stream(target(), request.copy(maxTokens = 4096)).toList().text())
        assertTrue("max_tokens" in AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject)
        val retried = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertFalse("max_tokens" in retried)
        assertTrue("stream_options" in retried)
    }

    private val useCompletionTokens =
        "Unsupported parameter: 'max_tokens' is not supported with this model. Use 'max_completion_tokens' instead."

    @Test
    fun `M-2 R7 resends the limit as max_completion_tokens when the server asks for it`() = runTest {
        server.enqueue(Scenario.http(400, message = useCompletionTokens), Scenario.text("ok"))
        assertEquals("ok", client.stream(target(), request.copy(maxTokens = 4096)).toList().text())
        server.takeRequest()
        val retried = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertFalse("max_tokens" in retried)
        assertEquals("4096", retried["max_completion_tokens"]!!.jsonPrimitive.content)
        assertTrue("stream_options" in retried)
    }

    @Test
    fun `M-2 the endpoint is remembered - the next request sends max_completion_tokens with no retry`() = runTest {
        server.enqueue(Scenario.http(400, message = useCompletionTokens), Scenario.text("ok"), Scenario.text("again"))
        client.stream(target(), request.copy(maxTokens = 4096)).toList()
        assertEquals("again", client.stream(target(), request.copy(maxTokens = 2048)).toList().text())
        server.takeRequest()
        server.takeRequest()
        val next = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertFalse("max_tokens" in next)
        assertEquals("2048", next["max_completion_tokens"]!!.jsonPrimitive.content)
    }

    @Test
    fun `R7 when no smaller request is accepted the first refusal is shown`() = runTest {
        server.enqueue(Scenario.http(400, message = "first"), Scenario.http(400, message = "second"))
        val events = client.stream(target(), request).toList()
        assertEquals(listOf(LlmEvent.Failed(LlmError.BadRequest(400, "first"), false)), events)
    }

    private val tool = com.ouor.localchat.llm.wire.WireTool(com.ouor.localchat.llm.wire.WireFunction("click", "d", kotlinx.serialization.json.JsonObject(emptyMap())))

    private fun sent() = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject

    @Test
    fun `R7 several refused fields are dropped one after another and remembered per value`() = runTest {
        server.enqueue(
            Scenario.http(400, message = "Unknown field: stream_options"),
            Scenario.http(422, message = "reasoning_effort: Input should be 'low' or 'high'"),
            Scenario.text("ok"), Scenario.text("again"), Scenario.text("other"),
        )
        val req = request.copy(tools = listOf(tool), reasoningEffort = "max")
        assertEquals("ok", client.stream(target(), req).toList().text())
        assertEquals("again", client.stream(target(), req).toList().text())
        client.stream(target(), req.copy(reasoningEffort = "high")).toList()
        repeat(3) { sent() }
        val again = sent()
        assertFalse("stream_options" in again)
        assertFalse("reasoning_effort" in again)
        assertTrue("tools" in again)
        assertEquals("another value is tried", "high", sent()["reasoning_effort"]!!.jsonPrimitive.content)
    }

    @Test
    fun `R7 a refusal that names nothing keeps the tools when leaving out the options is enough`() = runTest {
        server.enqueue(Scenario.http(400, message = "Bad Request"), Scenario.text("ok"))
        assertEquals("ok", client.stream(target(), request.copy(tools = listOf(tool), reasoningEffort = "high", maxTokens = 9)).toList().text())
        sent()
        assertEquals(setOf("model", "messages", "tools", "stream"), sent().keys)
    }

    @Test
    fun `R7 a model without tool support still answers, and the options are not blamed`() = runTest {
        val no = "this model does not support tools"
        server.enqueue(Scenario.http(400, message = no), Scenario.http(400, message = no), Scenario.text("ok"), Scenario.text("next"))
        val req = request.copy(tools = listOf(tool), reasoningEffort = "high")
        assertEquals("ok", client.stream(target(), req).toList().text())
        client.stream(target(), req).toList()
        repeat(2) { sent() }
        val answered = sent()
        assertFalse("tools" in answered)
        assertTrue("reasoning_effort" in answered)
        val next = sent()
        assertTrue("tools" in next && "reasoning_effort" in next)
    }

    @Test
    fun `R7 pictures a model cannot take become a text note`() = runTest {
        server.enqueue(Scenario.http(400, message = "unknown variant `image_url`, expected `text`"), Scenario.text("ok"))
        val content = AppJson.parseToJsonElement("""[{"type":"text","text":"look"},{"type":"image_url","image_url":{"url":"data:x"}}]""")
        assertEquals("ok", client.stream(target(), request.copy(messages = listOf(WireMessage("user", content)))).toList().text())
        sent()
        assertTrue(sent()["messages"].toString().contains("look\\n\\n[Image: not shown"))
    }

    @Test
    fun `a whole JSON answer or events under another content type are read`() = runTest {
        MockWebServer().apply { start() }.use { mock ->
            val whole = """{"choices":[{"message":{"content":"whole"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1.0,"completion_tokens":null}}"""
            mock.enqueue(MockResponse.Builder().setHeader("Content-Type", "application/json").body(whole).build())
            val events = """data: {"choices":[{"delta":{"content":"ev"}}]}""" + "\n\ndata: [DONE]\n\n"
            mock.enqueue(MockResponse.Builder().setHeader("Content-Type", "text/plain").body(events).build())
            val t = LlmTarget(mock.url("/v1").toString(), null, 0, allowHttp = true)
            assertEquals(listOf(LlmEvent.TextDelta("whole"), LlmEvent.Finished("stop", Usage(1, 0))), client.stream(t, request).toList())
            assertEquals("ev", client.stream(t, request).toList().text())
        }
    }

    @Test
    fun `chunks with unusual field shapes are read`() = runTest {
        server.enqueue(Scenario.raw(
            """data: {"choices":[{"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"hm"}]},{"type":"text","text":"hi"}]}}]}""" + "\n\n" +
                """data: {"choices":[{"delta":{"tool_calls":[{"id":"c","function":{"name":"click","arguments":{"a":1}}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":null}}""" + "\n\n",
        ))
        assertEquals(
            listOf(
                LlmEvent.ReasoningDelta("hm", "reasoning_content"), LlmEvent.TextDelta("hi"),
                LlmEvent.ToolCallsReady(listOf(ToolCallRequest("c", "click", """{"a":1}"""))), LlmEvent.Finished("tool_calls", Usage(0, 0)),
            ),
            run(),
        )
    }

    @Test
    fun `a rejected thinking DISABLED is dropped too - an answer beats the setting`() = runTest {
        server.enqueue(Scenario.http(400, message = "Unknown parameter: 'thinking'"), Scenario.text("ok"))
        val req = request.withReasoning(ReasoningWire.DEEPSEEK_THINKING, on = false, effort = null)
        assertEquals("ok", client.stream(target(), req).toList().text())
        assertTrue("thinking" in sent())
        assertFalse("thinking" in sent())
    }

    @Test
    fun `a side request (title, summary) may drop a rejected thinking DISABLED and retry once`() = runTest {
        // FB3 eng m4: complete() is not the main reply; a title that thinks first beats no title.
        server.enqueue(Scenario.http(400, message = "Unknown parameter: 'thinking'"), Scenario.text("ok"))
        val req = request.withReasoning(ReasoningWire.DEEPSEEK_THINKING, on = false, effort = null)
        assertEquals(LlmResult.Ok("ok", "stop", null), client.complete(target(), req).let { (it as LlmResult.Ok).copy(usage = null) })
        assertTrue("thinking" in AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject)
        assertFalse("thinking" in AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject)
    }

    @Test
    fun `audit 7 a rejected thinking ENABLED is stripped and retried once`() = runTest {
        server.enqueue(Scenario.http(400, message = "Unknown parameter: 'thinking'"), Scenario.text("ok"))
        val req = request.withReasoning(ReasoningWire.DEEPSEEK_THINKING, on = true, effort = null)
        assertEquals("ok", client.stream(target(), req).toList().text())
        server.takeRequest()
        assertFalse("thinking" in AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject)
    }

    @Test
    fun `error inside the stream is classified`() = runTest {
        server.enqueue(Scenario.raw("""data: {"error":{"message":"maximum context length is 10 tokens"}}""" + "\n\n"))
        assertEquals(
            listOf(LlmEvent.Failed(LlmError.ContextOverflow(null, "maximum context length is 10 tokens"), false)),
            run(),
        )
    }

    @Test
    fun `http base URL is refused unless allowed`() = runTest {
        val events = client.stream(target().copy(allowHttp = false), request).toList()
        // F-11: a setup problem, not a server 400 (no P-05 "turn features off" hint).
        val error = (events.single() as LlmEvent.Failed).error
        assertTrue("$error", error is LlmError.Config)
        assertEquals(com.ouor.localchat.core.model.ChatErrorKind.CONFIG, error.toChatError().kind)
    }

    @Test
    fun `complete collects the text`() = runTest {
        server.enqueue(Scenario.reasoning("hmm").text("Title"))
        assertEquals(LlmResult.Ok("Title", "stop", Usage(10, 5)), client.complete(target(), request))
    }

    @Test
    fun `listModels returns raw entries and throws classified errors`() = runTest {
        server.models = listOf("a", "b")
        assertEquals(listOf("a", "b"), client.listModels(target()).map { it["id"]!!.jsonPrimitive.content })

        MockWebServer().apply { start() }.use { mock ->
            mock.enqueue(MockResponse.Builder().code(401).body("""{"error":{"message":"bad"}}""").build())
            mock.enqueue(MockResponse.Builder().body("""{"models":[]}""").build())
            val t = LlmTarget(mock.url("/v1").toString(), "k", 0, allowHttp = true)
            try { client.listModels(t); fail() } catch (e: LlmException) { assertEquals(LlmError.Auth(401, "bad"), e.error) }
            try { client.listModels(t); fail() } catch (e: LlmException) { assertTrue(e.error is LlmError.Protocol) }
        }
    }

    @Test
    fun `cancelling the collector cancels the call at once`(): Unit = runBlocking {
        val canceled = CountDownLatch(1)
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) = canceled.countDown()
        }).build()
        MockWebServer().apply { start() }.use { mock ->
            // First delta, then the body trickles: the stream would take minutes to finish.
            val first = """data: {"choices":[{"delta":{"content":"a"}}]}""" + "\n\n"
            mock.enqueue(
                MockResponse.Builder().setHeader("Content-Type", "text/event-stream")
                    .body(first + "data: {}\n\n".repeat(200))
                    .throttleBody(first.length.toLong(), 1, TimeUnit.SECONDS)
                    .build(),
            )
            val started = System.nanoTime()
            val event = withTimeout(5_000) {
                ChatCompletionsClient(http, AppJson).stream(LlmTarget(mock.url("/").toString(), null, 0, true), request).first()
            }
            assertEquals(LlmEvent.TextDelta("a"), event)
            assertTrue("call not cancelled", canceled.await(1, TimeUnit.SECONDS))
            assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        }
    }

    @Test
    fun `reasoning wire mapping`() {
        val deepOff = request.withReasoning(ReasoningWire.DEEPSEEK_THINKING, on = false, effort = "high")
        assertEquals(Thinking.DISABLED, deepOff.thinking)
        assertEquals(null, deepOff.reasoningEffort)
        val deepOn = request.withReasoning(ReasoningWire.DEEPSEEK_THINKING, on = true, effort = "max")
        assertEquals(Thinking.ENABLED to "max", deepOn.thinking to deepOn.reasoningEffort)
        assertEquals("low", request.withReasoning(ReasoningWire.EFFORT, true, "low").reasoningEffort)
        assertEquals(request, request.withReasoning(ReasoningWire.EFFORT, false, "low"))
        assertEquals(request, request.withReasoning(ReasoningWire.ALWAYS_ON, true, "low"))
        assertEquals(request, request.withReasoning(null, true, "low"))
        assertTrue(AppJson.encodeToString(ChatRequest.serializer(), deepOff).contains(""""thinking":{"type":"disabled"}"""))
    }

    @Test
    fun `U-6 a slow first byte is waited for, a stall after it is not`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
        // Server takes 600 ms before any byte; the client's read timeout is 300 ms.
        mock.enqueue(MockResponse.Builder().setHeader("Content-Type", "text/event-stream").body(sse).headersDelay(600, TimeUnit.MILLISECONDS).build())
        // Headers at once, then 600 ms of silence before the body.
        mock.enqueue(MockResponse.Builder().setHeader("Content-Type", "text/event-stream").body(sse).bodyDelay(600, TimeUnit.MILLISECONDS).build())
        val http = OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build()
        val slow = ChatCompletionsClient(http, AppJson, firstByteTimeoutMs = 5_000)
        val target = LlmTarget(mock.url("/v1").toString(), null, maxRetries = 0, allowHttp = true)
        try {
            val first = slow.stream(target, request).toList()
            assertEquals("ok", first.text())
            assertTrue(first.last() is LlmEvent.Finished)
            val second = slow.stream(target, request).toList().last()
            assertTrue("$second", second is LlmEvent.Failed)
        } finally {
            mock.close()
        }
    }}
