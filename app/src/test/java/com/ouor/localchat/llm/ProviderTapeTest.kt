package com.ouor.localchat.llm

import com.ouor.localchat.core.AppJson
import com.ouor.localchat.core.model.ModelCapabilities
import com.ouor.localchat.core.model.ModelOverrides
import com.ouor.localchat.llm.wire.ChatRequest
import com.ouor.localchat.llm.wire.WireFunction
import com.ouor.localchat.llm.wire.WireFunctionCall
import com.ouor.localchat.llm.wire.WireMessage
import com.ouor.localchat.llm.wire.WireTool
import com.ouor.localchat.llm.wire.WireToolCall
import com.ouor.localchat.llm.wire.withReasoning
import com.ouor.localchat.provider.CapabilityResolver
import com.ouor.localchat.provider.KnownModels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * What the app sends for a model nobody configured, against whole recorded replies of DeepInfra, DeepSeek and
 * OpenRouter (2026-12-23). fixtures/providers/<name>.jsonl: `{model, case, request, status, type, body}` per exchange,
 * retries included; <name>.models.json: those models' `/models` entries.
 *
 * Record again (spends a few cents): LOCALCHAT_RECORD=deepinfra,deepseek,openrouter,thehive with <NAME>_API_KEY set.
 */
class ProviderTapeTest {

    private class Provider(val baseUrl: String, val models: List<String>)

    private val providers = mapOf(
        "deepseek" to Provider("https://api.deepseek.com", listOf("deepseek-flash", "deepseek-v4-pro")),
        "thehive" to Provider("https://api.thehive.ai/api/v3", listOf("deepseek-ai/deepseek-v4.1-flash-1017", "deepseek-ai/deepseek-v4.1-flash-1214", "zai-org/glm-5.3-flash")),
        "deepinfra" to Provider(
            "https://api.deepinfra.com/v1/openai",
            """anthropic/claude-haiku-4-5 google/gemini-3.1-flash-lite openai/gpt-oss-120b moonshotai/Kimi-K3 zai-org/GLM-5.3-Flash
            Qwen/Qwen2.5-72B-Instruct deepseek-ai/DeepSeek-R1-0528 mistralai/Mistral-Small-3.2-24B-Instruct-2506 meta-llama/Meta-Llama-3.1-8B-Instruct-Turbo
            google/gemma-3-27b-it""".split(Regex("\\s+")),
        ),
        "openrouter" to Provider(
            "https://openrouter.ai/api/v1",
            """anthropic/claude-sonnet-5.6 ~openai/gpt-mini-latest ~google/gemini-flash-latest ~x-ai/grok-latest mistralai/mistral-small-2603
            qwen/qwen4-35b-a3b cohere/command-r7b-12-2024 amazon/nova-micro-v1 perplexity/sonar gryphe/mythomax-l2-13b""".split(Regex("\\s+")),
        ),
    )

    private val dir = File("src/test/resources/fixtures/providers")

    private fun tool(name: String, about: String, parameters: String) =
        WireTool(WireFunction(name, about, AppJson.parseToJsonElement(parameters).jsonObject))

    private val tools = listOf(
        tool("open_tab", "Open a url in a new tab", """{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}"""),
        tool("read_page", "Read the current page. No arguments needed.", """{"type":"object","properties":{}}"""),
    )
    private val png = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAAfElEQVR4nNXOQREAMAjAsK7+PTMRPLhGQd7QJnESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ESJ3ES53Vg6wNShQF/fRSLfgAAAABJRU5ErkJggg=="

    private fun text(role: String, text: String) = WireMessage(role, JsonPrimitive(text))

    /** The two shapes a chat has: a first question with the tools on, and one after a call another model made, with a picture. */
    private fun requests(model: String, caps: ModelCapabilities): Map<String, ChatRequest> {
        val spec = caps.reasoning.value
        val offered = tools.takeIf { caps.toolCalling.value }
        val picture = WireMessage("user", JsonArray(listOf(
            buildJsonObject { put("type", "text"); put("text", "This is the page. Its colour, in one word?") },
            buildJsonObject { put("type", "image_url"); put("image_url", buildJsonObject { put("url", png) }) },
        )))
        val system = text("system", "You are a helpful assistant.")
        return mapOf(
            "first" to listOf(system, text("user", "Open example.com with your tool. Without tools, just say hi.")),
            "after" to listOf(
                system, text("user", "Read the page"),
                WireMessage("assistant", toolCalls = listOf(WireToolCall("functions.read_page:0", WireFunctionCall("read_page", "{}")))),
                WireMessage("tool", JsonPrimitive("Page says: hello"), toolCallId = "functions.read_page:0"),
                text("assistant", "It says hello."),
                if (caps.imageInput.value) picture else text("user", "Say it in one word."),
            ),
        ).mapValues { (_, messages) -> ChatRequest(model, messages, tools = offered).withReasoning(spec?.wire, spec != null, spec?.defaultEffort) }
    }

    private fun caps(entry: JsonObject, baseUrl: String): ModelCapabilities {
        val id = entry.getValue("id").jsonPrimitive.content
        return CapabilityResolver.resolve(ModelOverrides(), entry, KnownModels.find(id, KnownModels.hostOf(baseUrl)))
    }

    /** How a request ended, in one line. */
    private fun outcome(events: List<LlmEvent>): String = when (val end = events.last()) {
        is LlmEvent.Finished -> {
            val calls = events.filterIsInstance<LlmEvent.ToolCallsReady>().flatMap { it.calls }
            for (c in calls) assertTrue("${c.name} ${c.argumentsJson}", AppJson.parseToJsonElement(c.argumentsJson) is JsonObject)
            "ok calls=${calls.size} text=${events.filterIsInstance<LlmEvent.TextDelta>().sumOf { it.text.length }} reasoning=${events.any { it is LlmEvent.ReasoningDelta }}"
        }
        is LlmEvent.Failed -> "FAILED ${end.error}"
        else -> "no end"
    }

    @Test
    fun `every recorded model answers without being configured`() = runBlocking {
        val problems = mutableListOf<String>()
        for ((name, provider) in providers) {
            if (name == "thehive") continue // not recorded: the key at hand was refused (401)
            val tape = File(dir, "$name.jsonl").readLines().map { AppJson.parseToJsonElement(it).jsonObject }
            val left = tape.groupBy { it.getValue("model").jsonPrimitive.content + " " + it.getValue("case").jsonPrimitive.content }.mapValues { ArrayDeque(it.value) }
            var playing = ""
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val t = left[playing]?.removeFirstOrNull() ?: return MockResponse.Builder().code(418).body("nothing left on tape").build()
                        return MockResponse.Builder().code(t.getValue("status").jsonPrimitive.int).setHeader("Content-Type", t.getValue("type").jsonPrimitive.content)
                            .setHeader("Retry-After", "0").body(t.getValue("body").jsonPrimitive.content).build()
                    }
                }
                server.start()
                val client = ChatCompletionsClient(OkHttpClient(), AppJson)
                val entries = AppJson.parseToJsonElement(File(dir, "$name.models.json").readText()) as JsonArray
                for (entry in entries.map { it.jsonObject }) {
                    val model = entry.getValue("id").jsonPrimitive.content
                    for ((case, request) in requests(model, caps(entry, provider.baseUrl))) {
                        playing = "$model $case"
                        if (playing !in left) continue
                        val result = outcome(client.stream(LlmTarget(server.url("/v1").toString(), "k", 2, allowHttp = true), request).toList())
                        if (!result.startsWith("ok")) problems += "$name $playing: $result"
                    }
                }
            }
        }
        assertEquals("", problems.joinToString("\n"))
    }

    @Test
    fun record() = runBlocking(Dispatchers.IO) {
        val names = System.getenv("LOCALCHAT_RECORD").orEmpty().split(',').filter { it.isNotBlank() }
        assumeTrue(names.isNotEmpty())
        dir.mkdirs()
        for (name in names) {
            val provider = providers.getValue(name)
            val key = System.getenv("${name.uppercase()}_API_KEY")!!
            val list = ChatCompletionsClient(OkHttpClient(), AppJson).listModels(LlmTarget(provider.baseUrl, key, 0, allowHttp = false))
            val byId = list.associateBy { it.getValue("id").jsonPrimitive.content }
            println("## $name: ${list.size} models, ${list.count(CapabilityResolver::canChat)} chat; not listed: ${provider.models - byId.keys}")
            val entries = provider.models.mapNotNull { byId[it] }
            File(dir, "$name.models.json").writeText(entries.joinToString(",\n", "[\n", "\n]\n"))
            val tape = ConcurrentHashMap<String, ConcurrentLinkedQueue<String>>()
            val gate = Semaphore(10)
            val report = entries.map { entry ->
                async {
                    gate.withPermit {
                        val model = entry.getValue("id").jsonPrimitive.content
                        val caps = caps(entry, provider.baseUrl)
                        val one = StringBuilder("$model tools=${caps.toolCalling.value} image=${caps.imageInput.value} ctx=${caps.contextWindow.value} effort=${caps.reasoning.value?.defaultEffort}")
                        val saved = tape.getOrPut(model) { ConcurrentLinkedQueue() }
                        var case = ""
                        val recorder = Interceptor { chain ->
                            val sent = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                            val response: Response = chain.proceed(chain.request())
                            val type = response.header("Content-Type") ?: "application/json"
                            val body = response.body.string()
                            saved += buildJsonObject {
                                put("model", model); put("case", case); put("request", AppJson.parseToJsonElement(sent))
                                put("status", response.code); put("type", type); put("body", body)
                            }.toString().also { check(key !in it) }
                            one.append("\n    $case ${response.code}").append(if (response.code == 200) "" else " " + body.take(260).replace("\n", " "))
                            response.newBuilder().body(body.toResponseBody(response.body.contentType())).build()
                        }
                        val client = ChatCompletionsClient(OkHttpClient.Builder().addInterceptor(recorder).callTimeout(50, TimeUnit.SECONDS).build(), AppJson)
                        for ((c, request) in requests(model, caps)) {
                            case = c
                            val events = client.stream(LlmTarget(provider.baseUrl, key, 1, allowHttp = false), request).toList()
                            one.append("\n    => $c ${outcome(events)}")
                        }
                        one.toString()
                    }
                }
            }.awaitAll()
            File(dir, "$name.jsonl").writeText(entries.flatMap { tape[it.getValue("id").jsonPrimitive.content].orEmpty() }.joinToString("") { it + "\n" })
            println(report.joinToString("\n"))
        }
    }
}
