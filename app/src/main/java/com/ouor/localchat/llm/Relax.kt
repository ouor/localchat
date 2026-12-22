package com.ouor.localchat.llm

import com.ouor.localchat.llm.wire.ChatRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** R7: smaller versions of a request a server refused. Pure; [ChatCompletionsClient] sends them. */
internal object Relax {

    /** [options]: the option values left out, as remembered per model. Tools and images are never remembered. */
    class Fallback(val request: ChatRequest, val what: String, val options: Set<String> = emptySet())

    private class Option(val field: String, val value: (ChatRequest) -> Any?, val drop: (ChatRequest) -> ChatRequest)

    private val options = listOf(
        Option("stream_options", { it.streamOptions?.let { _ -> "on" } }, { it.copy(streamOptions = null) }),
        // Dropping "disabled" may leave a server reasoning by default: slower, but an answer.
        Option("thinking", { it.thinking?.type }, { it.copy(thinking = null) }),
        Option("reasoning_effort", { it.reasoningEffort }, { it.copy(reasoningEffort = null) }),
        Option("max_tokens", { it.maxTokens }, { it.copy(maxTokens = null) }),
        Option(
            "reasoning_content",
            { r -> "sent back".takeIf { r.messages.any { it.reasoningContent != null || it.reasoning != null } } },
            { r -> r.copy(messages = r.messages.map { it.copy(reasoningContent = null, reasoning = null) }) },
        ),
        // Another model's ids in the same chat: Claude takes [a-zA-Z0-9_-] only, Mistral exactly nine letters or digits.
        Option(TOOL_ID, { r -> "as given".takeIf { r.messages.any { m -> m.toolCalls.orEmpty().any { !PLAIN_ID.matches(it.id) } } } }, ::plainIds),
    )

    private fun Option.key(request: ChatRequest) = value(request)?.let { "$field=$it" }

    /** [request] without the option values in [refused]. */
    fun without(request: ChatRequest, refused: Set<String>): ChatRequest =
        options.fold(request) { r, o -> if (o.key(r)?.let { it in refused } == true) o.drop(r) else r }

    /** [request] without the one thing [error] names, or null. A 5xx counts too: some local servers answer 500 to an unknown field. */
    fun named(request: ChatRequest, error: LlmError): Fallback? {
        if (error !is LlmError.BadRequest && error !is LlmError.ServerBusy) return null
        val message = error.serverMessage ?: return null
        options.firstOrNull { it.key(request) != null && names(message, it.field) }
            ?.let { return Fallback(it.drop(request), it.field, setOfNotNull(it.key(request))) }
        return when {
            // FB3 QA M1: tool_choice only rides on tools listed for the history, so both go.
            request.toolChoice != null && "tool_choice" in message -> Fallback(noTools(request), "tool_choice")
            hasImages(request) && IMAGE.containsMatchIn(message) -> Fallback(noImages(request), "images")
            else -> null
        }
    }

    /** For a refusal that names nothing we know: each optional group left out in turn, then all of them. */
    fun fallbacks(request: ChatRequest, error: LlmError): List<Fallback> {
        // The order of the messages is not an option; StepPolicy moves the note that causes this.
        if (ROLE.containsMatchIn(error.serverMessage.orEmpty())) return emptyList()
        val keys = options.mapNotNull { it.key(request) }.toSet()
        val plain = without(request, keys)
        return listOf(
            Fallback(plain, "options", keys),
            Fallback(noTools(request), "tools"),
            Fallback(noImages(request), "images"),
            Fallback(noImages(noTools(plain)), "options, tools and images"),
        ).filter { it.request != request }.distinctBy { it.request }
    }

    fun quoted(message: String, field: String) = Regex("""["'`]$field\b""").containsMatchIn(message)

    /** `thinking` is also an English word and `reasoning_content` is also asked for, so those must be quoted. */
    private fun names(message: String, field: String) = when (field) {
        "thinking", "reasoning_content" -> quoted(message, field)
        TOOL_ID -> TOOL_ID_ERROR.containsMatchIn(message)
        "max_tokens" -> "max_tokens" in message || "max_completion_tokens" in message
        else -> field in message
    }

    /** Every call renumbered in order; a result keeps following the newest call that had its id. */
    private fun plainIds(r: ChatRequest): ChatRequest {
        var n = 0
        val ids = mutableMapOf<String, String>()
        return r.copy(messages = r.messages.map { m ->
            m.copy(
                toolCalls = m.toolCalls?.map { c -> c.copy(id = "call%05d".format(java.util.Locale.ROOT, ++n).also { ids[c.id] = it }) },
                toolCallId = m.toolCallId?.let { ids[it] ?: it },
            )
        })
    }

    private fun noTools(r: ChatRequest) = r.copy(tools = null, toolChoice = null)

    private fun isImage(part: Any?) = ((part as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "image_url"

    private fun hasImages(r: ChatRequest) = r.messages.any { m -> (m.content as? JsonArray)?.any(::isImage) == true }

    /** The model is told a picture was there, so it can say it did not see it. */
    private fun noImages(r: ChatRequest) = if (!hasImages(r)) r else r.copy(
        messages = r.messages.map { m ->
            val parts = m.content as? JsonArray ?: return@map m
            m.copy(content = JsonPrimitive(parts.joinToString("\n\n") { if (isImage(it)) NO_IMAGE else ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty() }))
        },
    )

    private const val NO_IMAGE = "[Image: not shown, this model cannot view images]"
    private const val TOOL_ID = "tool_call_id"
    private val PLAIN_ID = Regex("[a-zA-Z0-9]{9}")
    private val TOOL_ID_ERROR = Regex("""tool[_ ]?(use|calls?)(\[\d+])?[`'"]?[._ ]ids?\b""", RegexOption.IGNORE_CASE)
    private val ROLE = Regex("\\broles?\\b", RegexOption.IGNORE_CASE)
    private val IMAGE = Regex("image|vision|multi-?modal", RegexOption.IGNORE_CASE)
}
