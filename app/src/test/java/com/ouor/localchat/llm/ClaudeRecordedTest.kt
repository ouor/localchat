package com.ouor.localchat.llm

import com.ouor.localchat.core.AppJson
import com.ouor.localchat.core.model.ModelOverrides
import com.ouor.localchat.llm.wire.ChatRequest
import com.ouor.localchat.provider.CapabilityResolver
import com.ouor.localchat.provider.KnownModels
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Whole replies of the real Claude API (its OpenAI layer), recorded 2026-12-23 for every Opus, Sonnet and Haiku it
 * serves, played back by a local server. fixtures/claude/<model>.jsonl: one `{case, request, status, body}` per line.
 */
class ClaudeRecordedTest {

    private class Tape(val case: String, val request: JsonObject, val status: Int, val body: String)

    private val server = MockWebServer()
    private val client = ChatCompletionsClient(OkHttpClient(), AppJson)
    private val models = AppJson.parseToJsonElement(resource("models.json")).jsonObject.getValue("data").jsonArray.map { it.jsonObject }
    private val ids = models.map { it.getValue("id").jsonPrimitive.content }.filter { "fable" !in it }
    private val tapes = ids.associateWith { id ->
        resource("$id.jsonl").lines().filter { it.isNotBlank() }.map { AppJson.parseToJsonElement(it).jsonObject }.map {
            Tape(it.getValue("case").jsonPrimitive.content, it.getValue("request").jsonObject, it.getValue("status").jsonPrimitive.int, it.getValue("body").jsonPrimitive.content)
        }
    }

    private fun resource(name: String) = javaClass.getResource("/fixtures/claude/$name")!!.readText()

    private fun tape(model: String, case: String) = tapes.getValue(model).first { it.case == case }

    @Before
    fun start() = server.start()

    @After
    fun close() = server.close()

    /** Sends [tape]'s request through the app's client; the server answers with [tape], then [then]. */
    private fun play(tape: Tape, vararg then: Tape): List<LlmEvent> = runBlocking {
        for (t in listOf(tape, *then)) {
            val type = if (t.body.startsWith("data:")) "text/event-stream; charset=utf-8" else "application/json"
            server.enqueue(MockResponse.Builder().code(t.status).setHeader("Content-Type", type).body(t.body).build())
        }
        val request = AppJson.decodeFromJsonElement(ChatRequest.serializer(), tape.request)
        client.stream(LlmTarget(server.url("/v1").toString(), "test-key", 0, allowHttp = true), request).toList()
    }

    private fun List<LlmEvent>.text() = filterIsInstance<LlmEvent.TextDelta>().joinToString("") { it.text }

    /** The text of a recorded reply, read without the app's code. */
    private fun rawText(body: String): String =
        (if (body.startsWith("data:")) body.lines().filter { it.startsWith("data: {") }.map { it.removePrefix("data: ") } else listOf(body)).joinToString("") { line ->
            AppJson.parseToJsonElement(line).jsonObject["choices"]?.jsonArray.orEmpty().joinToString("") { c ->
                val part = (c.jsonObject["delta"] ?: c.jsonObject["message"])?.jsonObject
                (part?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
            }
        }

    @Test
    fun `every recorded answer is read whole`() {
        assertEquals(13, ids.size)
        for ((model, list) in tapes) for (tape in list.filter { it.status == 200 }) {
            val events = play(tape)
            val name = "$model ${tape.case}"
            assertTrue("$name ended with ${events.last()}", events.last() is LlmEvent.Finished)
            assertEquals(name, rawText(tape.body), events.text())
            val calls = events.filterIsInstance<LlmEvent.ToolCallsReady>().flatMap { it.calls }
            assertEquals(name, Regex(""""id":"toolu_""").findAll(tape.body).count(), calls.size)
            for (call in calls) {
                assertTrue(name, AppJson.parseToJsonElement(call.argumentsJson) is JsonObject)
                assertTrue(name, call.name in setOf("open_tab", "read_page"))
            }
            if (tape.request["stream_options"] != null) assertTrue(name, (events.last() as LlmEvent.Finished).usage != null)
        }
    }

    @Test
    fun `two calls at once keep their own arguments`() {
        for (model in ids) {
            val calls = play(tape(model, "two_tools")).filterIsInstance<LlmEvent.ToolCallsReady>().single().calls
            val urls = calls.map { AppJson.parseToJsonElement(it.argumentsJson).jsonObject.getValue("url").jsonPrimitive.content }
            assertEquals(model, 2, urls.size)
            assertTrue(model, "example.com" in urls[0] && "example.org" in urls[1])
        }
    }

    @Test
    fun `a refused setting is dropped and the answer still comes`() {
        for ((model, list) in tapes) for (case in listOf("think_en", "think_dis")) {
            val refused = list.firstOrNull { it.case == case && it.status == 400 } ?: continue
            val before = server.requestCount
            val events = play(refused, tape(model, "plain"))
            assertEquals("$model $case", rawText(tape(model, "plain").body), events.text())
            repeat(server.requestCount - before - 1) { server.takeRequest() }
        }
    }

    @Test
    fun `call ids from another provider are renumbered when refused, and from then on`() {
        for (model in ids.filter { m -> tapes.getValue(m).any { it.case == "badid" } }) {
            while (server.takeRequest(0, java.util.concurrent.TimeUnit.SECONDS) != null) Unit
            val events = play(tape(model, "badid"), tape(model, "toolresult"))
            assertEquals(model, rawText(tape(model, "toolresult").body), events.text())
            server.takeRequest()
            val sent = AppJson.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
            val messages = sent.getValue("messages").jsonArray.map { it.jsonObject }
            val call = messages.firstNotNullOf { it["tool_calls"] }.jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content
            assertTrue(call, Regex("[a-zA-Z0-9]{9}").matches(call))
            assertEquals(call, messages.firstNotNullOf { it["tool_call_id"] }.jsonPrimitive.content)
            assertTrue("the tools stay", sent["tools"] != null)
            // Remembered: the next request goes out renumbered at once.
            val before = server.requestCount
            val again = Tape("badid", tape(model, "badid").request, 200, tape(model, "toolresult").body)
            assertTrue(play(again).last() is LlmEvent.Finished)
            assertEquals(1, server.requestCount - before)
        }
    }

    @Test
    fun `the version header goes only to a server that asks for it`() = runBlocking {
        // OpenRouter answers the header with 20 Claude Code ids instead of its 468 models.
        val target = LlmTarget(server.url("/v1").toString(), "test-key", 0, allowHttp = true)
        server.enqueue(MockResponse.Builder().body("""{"data":[{"id":"a"}]}""").build())
        assertEquals(1, client.listModels(target).size)
        assertEquals(null, server.takeRequest().headers["anthropic-version"])

        server.enqueue(MockResponse.Builder().code(400).body("""{"type":"error","error":{"type":"invalid_request_error","message":"anthropic-version: header is required"}}""").build())
        server.enqueue(MockResponse.Builder().body(resource("models.json")).build())
        assertEquals(models.size, client.listModels(target).size)
        server.takeRequest()
        assertEquals("2023-06-01", server.takeRequest().headers["anthropic-version"])
    }

    @Test
    fun `every model offers tools, images and its window from the recorded list`() {
        for (entry in models) {
            val id = entry.getValue("id").jsonPrimitive.content
            val caps = CapabilityResolver.resolve(ModelOverrides(), entry, KnownModels.find(id, "api.anthropic.com"))
            assertTrue(id, caps.toolCalling.value && caps.imageInput.value)
            assertEquals(id, entry.getValue("max_input_tokens").jsonPrimitive.int, caps.contextWindow.value)
            assertEquals(id, entry.getValue("max_tokens").jsonPrimitive.int, caps.maxOutputTokens.value)
        }
    }
}
