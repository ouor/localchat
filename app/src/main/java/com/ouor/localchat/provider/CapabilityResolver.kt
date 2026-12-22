package com.ouor.localchat.provider

import com.ouor.localchat.core.model.CapSource
import com.ouor.localchat.core.model.ModelCapabilities
import com.ouor.localchat.core.model.ModelInfo
import com.ouor.localchat.core.model.ModelOverrides
import com.ouor.localchat.core.model.ReasoningSpec
import com.ouor.localchat.core.model.ReasoningWire
import com.ouor.localchat.core.model.Sourced
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * P-04: ① user ② `/models` extension fields ③ [KnownModels] ④ unknown (architecture 3.4 table).
 * An unknown model is taken to have tools and image input: a server that refuses them still answers (llm.Relax),
 * while "off" made the user fill in every model by hand.
 * Pure; the only place that decides a model's capabilities.
 */
object CapabilityResolver {

    fun resolve(user: ModelOverrides, server: JsonObject?, known: KnownModels.Known?): ModelCapabilities {
        val features = server?.get("capabilities") as? JsonObject
        val params = server?.strings("supported_parameters")
        val meta = server?.get("metadata") as? JsonObject // DeepInfra
        val tags = meta?.strings("tags")
        val serverImage = (server?.strings("input_modalities") ?: (server?.get("architecture") as? JsonObject)?.strings("input_modalities"))?.let { "image" in it }
            ?: tags?.let { "vision" in it || "vlm" in it } ?: features?.bool("vision") ?: (features?.get("image_input") as? JsonObject)?.bool("supported")
        val serverTools = params?.let { "tools" in it } ?: features?.bool("function_calling")
        // DeepSeek: effort; OpenRouter: reasoning. The server never says how to switch it; that comes from known models only.
        val wire = known?.reasoning?.wire?.takeIf { it != ReasoningWire.ALWAYS_ON } ?: ReasoningWire.EFFORT
        val serverReasoning = (server?.get("effort") as? JsonObject)?.let {
            ReasoningSpec(it.strings("supported_levels").orEmpty(), it.string("default_level"), wire)
        } ?: (server?.get("reasoning") as? JsonObject)?.let { r ->
            val efforts = r.strings("supported_efforts").orEmpty().filter { it != "none" }.reversed() // listed from the highest
            if (efforts.isEmpty()) null else ReasoningSpec(efforts, r.string("default_effort")?.takeIf { it in efforts } ?: efforts.first(), wire)
        }
        return ModelCapabilities(
            toolCalling = pick(user.toolCalling, serverTools, known?.toolCalling, true),
            imageInput = pick(user.imageInput, serverImage, known?.imageInput, true),
            reasoning = reasoning(user, pick(null, serverReasoning, known?.reasoning, null)),
            contextWindow = pick(user.contextWindow, server?.firstInt("context_window", "context_length", "max_model_len", "max_context_length", "max_input_tokens") ?: meta?.int("context_length"), known?.contextWindow, null),
            maxOutputTokens = pick(
                user.maxOutputTokens,
                server?.firstInt("max_output_tokens", "max_completion_tokens")
                    ?: (server?.get("top_provider") as? JsonObject)?.int("max_completion_tokens")
                    // Claude: max_tokens next to max_input_tokens is the output limit.
                    ?: server?.int("max_tokens")?.takeIf { server.int("max_input_tokens") != null },
                known?.maxOutputTokens, null,
            ),
        )
    }

    /** False only for a model the server says cannot chat (image, speech, embeddings): it is left out of the list. */
    fun canChat(server: JsonObject): Boolean {
        val output = server.strings("output_modalities") ?: (server["architecture"] as? JsonObject)?.strings("output_modalities")
        if (output != null) return "text" in output
        val tags = (server["metadata"] as? JsonObject)?.strings("tags").orEmpty()
        return "chat" in tags || tags.none { it in NOT_CHAT }
    }

    private val NOT_CHAT = setOf("embed", "image-gen", "video-gen", "tts", "stt")

    /** user > server `name` > model id. */
    fun displayName(modelId: String, user: ModelOverrides, server: JsonObject?): String =
        user.displayName?.takeIf { it.isNotBlank() } ?: server?.string("name")?.takeIf { it.isNotBlank() }
            ?: server?.string("display_name")?.takeIf { it.isNotBlank() } ?: modelId

    private fun reasoning(user: ModelOverrides, auto: Sourced<ReasoningSpec?>): Sourced<ReasoningSpec?> = when {
        user.reasoning == false -> Sourced(null, CapSource.USER)
        user.reasoning == true || user.reasoningEfforts != null -> {
            val base = auto.value ?: ReasoningSpec(emptyList(), null, ReasoningWire.EFFORT)
            val efforts = user.reasoningEfforts ?: base.efforts
            Sourced(base.copy(efforts = efforts, defaultEffort = base.defaultEffort?.takeIf { it in efforts }), CapSource.USER)
        }
        else -> auto
    }

    private fun <T> pick(user: T?, server: T?, known: T?, none: T): Sourced<T> = when {
        user != null -> Sourced(user, CapSource.USER)
        server != null -> Sourced(server, CapSource.SERVER)
        known != null -> Sourced(known, CapSource.DEFAULT)
        else -> Sourced(none, CapSource.UNKNOWN)
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
    private fun JsonObject.firstInt(vararg keys: String) = keys.firstNotNullOfOrNull { int(it) }
    private fun JsonObject.bool(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.strings(key: String) = (get(key) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}

/**
 * How to switch reasoning in a request for this model (pass to `ChatRequest.withReasoning`).
 * Falls back to [KnownModels] so a DeepSeek model the user turned reasoning off for still gets
 * `thinking: disabled` (its default is ON). Only a user "off" falls back (U-1).
 */
val ModelInfo.reasoningWire: ReasoningWire?
    get() = caps.reasoning.value?.wire
        // shortcut: ModelInfo has no host, so a user "off" on a deepseek-* id elsewhere also sends `thinking: disabled`; pass the host from ProviderModelPort when chat can take it.
        ?: KnownModels.find(modelId, KnownModels.DEEPSEEK_HOST)?.reasoning?.wire?.takeIf { caps.reasoning.source == CapSource.USER }
