package com.ouor.localchat.llm.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * One `data:` line of a streamed completion. Only the fields we read; everything else
 * (`reasoning_details`, `logprobs`, ids) is dropped by `ignoreUnknownKeys`.
 */
@Serializable
data class ChatChunk(
    val choices: List<ChunkChoice> = emptyList(),
    val usage: WireUsage? = null,
    /** Some servers report failures inside the stream (`{"error":{…}}`). Kept raw: shapes differ. */
    val error: JsonElement? = null,
) {
    companion object {
        /** One chunk, or null when it is not a JSON object. Servers vary the shapes, so a chunk that does not fit is read field by field. */
        fun read(json: Json, data: String): ChatChunk? =
            runCatching { json.decodeFromString(serializer(), data) }
                .recoverCatching { lenient(json.parseToJsonElement(data) as JsonObject) }
                .getOrNull()

        private fun lenient(o: JsonObject) = ChatChunk(
            choices = objects(o["choices"]).map { c ->
                val d = (c["delta"] ?: c["message"]) as? JsonObject
                ChunkChoice(delta = d?.let(::delta), finishReason = text(c["finish_reason"]))
            },
            usage = (o["usage"] as? JsonObject)?.let { u ->
                WireUsage(
                    int(u["prompt_tokens"]) ?: 0, int(u["completion_tokens"]) ?: 0, int(u["prompt_cache_hit_tokens"]),
                    (u["prompt_tokens_details"] as? JsonObject)?.let { PromptTokensDetails(int(it["cached_tokens"])) },
                )
            },
            error = o["error"]?.takeUnless { it is JsonNull },
        )

        private fun delta(d: JsonObject): ChunkDelta {
            // Mistral: content is a list of {"type":"text","text":…} and {"type":"thinking","thinking":[{…}]} parts.
            val parts = objects(d["content"])
            val thought = parts.mapNotNull { p -> p["thinking"]?.let { text(it) ?: objects(it).joinToString("") { t -> text(t["text"]).orEmpty() } } }
            return ChunkDelta(
                content = text(d["content"]) ?: parts.mapNotNull { text(it["text"]) }.joinToString(""),
                reasoningContent = text(d["reasoning_content"]) ?: thought.joinToString("").ifEmpty { null },
                reasoning = text(d["reasoning"]),
                refusal = text(d["refusal"]),
                toolCalls = objects(d["tool_calls"]).map { t ->
                    val f = t["function"] as? JsonObject
                    // Arguments may come as an object instead of its text.
                    val args = f?.get("arguments")?.let { text(it) ?: (it as? JsonObject)?.toString() }
                    ToolCallDelta(int(t["index"]), text(t["id"]), FunctionDelta(text(f?.get("name")), args))
                },
            )
        }

        private fun objects(e: JsonElement?) = (e as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        private fun text(e: JsonElement?) = (e as? JsonPrimitive)?.contentOrNull
        private fun int(e: JsonElement?) = (e as? JsonPrimitive)?.doubleOrNull?.toInt()
    }
}

@Serializable
data class ChunkChoice(
    val delta: ChunkDelta? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
    /** The whole answer, from a server that ignored `stream`. */
    val message: ChunkDelta? = null,
)

@Serializable
data class ChunkDelta(
    val content: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    val reasoning: String? = null,
    val refusal: String? = null,
    @SerialName("tool_calls") val toolCalls: List<ToolCallDelta>? = null,
)

@Serializable
data class ToolCallDelta(
    val index: Int? = null,
    val id: String? = null,
    val function: FunctionDelta? = null,
)

@Serializable
data class FunctionDelta(val name: String? = null, val arguments: String? = null)

@Serializable
data class WireUsage(
    @SerialName("prompt_tokens") val promptTokens: Int = 0,
    @SerialName("completion_tokens") val completionTokens: Int = 0,
    /** DeepSeek. */
    @SerialName("prompt_cache_hit_tokens") val promptCacheHitTokens: Int? = null,
    /** OpenAI. */
    @SerialName("prompt_tokens_details") val promptTokensDetails: PromptTokensDetails? = null,
)

@Serializable
data class PromptTokensDetails(@SerialName("cached_tokens") val cachedTokens: Int? = null)
