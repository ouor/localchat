package com.ouor.localchat.provider

import com.ouor.localchat.core.model.ReasoningSpec
import com.ouor.localchat.core.model.ReasoningWire

/** What public models can do, bundled so a new endpoint works without typing it in (model-catalog.tsv, see scripts/). */
internal object ModelCatalog {

    private val models: Map<String, KnownModels.Known> by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/model-catalog.tsv")) { "model-catalog.tsv is missing" }
        stream.bufferedReader().useLines { lines ->
            lines.filter { it.isNotEmpty() && it[0] != '#' }.associate { line ->
                val (id, flags, context, output, efforts) = line.split('\t')
                id to KnownModels.Known('t' in flags, 'i' in flags, if ('r' in flags) reasoning(efforts) else null, context.toIntOrNull(), output.toIntOrNull())
            }
        }
    }

    /** The entry for [modelId], or for the longest known id it starts with (`claude-x-20260101`, `qwen3-8b-gguf`). */
    fun find(modelId: String): KnownModels.Known? {
        var id = key(modelId)
        models[id]?.let { return it }
        while (id.length >= MIN_ID) {
            models[id]?.let { return it }
            id = id.substringBeforeLast('-', "")
        }
        return null
    }

    private fun key(modelId: String) = KnownModels.normalize(modelId).replace(Regex("[._ @]"), "-")

    /** No effort levels = nobody says how to switch it over this API, so nothing is sent. */
    private fun reasoning(efforts: String): ReasoningSpec {
        val levels = efforts.split(',').filter { it.isNotEmpty() }
        if (levels.isEmpty()) return ReasoningSpec(emptyList(), null, ReasoningWire.ALWAYS_ON)
        return ReasoningSpec(levels, listOf("medium", "high").firstOrNull { it in levels } ?: levels.first(), ReasoningWire.EFFORT)
    }

    private const val MIN_ID = 5
}
