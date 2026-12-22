package com.ouor.localchat.provider

import com.ouor.localchat.core.model.ReasoningSpec
import com.ouor.localchat.core.model.ReasoningWire

/**
 * What public models can do, so a new endpoint works without typing it in: the bundled model-catalog.tsv until
 * [CatalogRefresh] brings a newer one. Both are made by [ModelsDev].
 */
internal object ModelCatalog {

    private val bundled: Map<String, KnownModels.Known> by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/model-catalog.tsv")) { "model-catalog.tsv is missing" }
        parse(stream.bufferedReader().use { it.readText() })
    }

    @Volatile private var newer: Map<String, KnownModels.Known>? = null

    /** Takes [tsv] over the bundled list. False (and nothing changes) when it is not a whole list. */
    fun use(tsv: String): Boolean {
        val read = runCatching { parse(tsv) }.getOrNull()?.takeIf { it.size >= MIN_MODELS } ?: return false
        newer = read
        return true
    }

    private fun parse(tsv: String) = tsv.lineSequence().filter { it.isNotEmpty() && it[0] != '#' }.associate { line ->
        val (id, flags, context, output, efforts) = line.split('\t')
        id to KnownModels.Known('t' in flags, 'i' in flags, if ('r' in flags) reasoning(efforts) else null, context.toIntOrNull(), output.toIntOrNull())
    }

    /** The entry for [modelId], or for the longest known id it starts with (`claude-x-20260101`, `qwen3-8b-gguf`). */
    fun find(modelId: String): KnownModels.Known? {
        val models = newer ?: bundled
        var id = key(modelId)
        models[id]?.let { return it }
        while (id.length >= MIN_ID) {
            models[id]?.let { return it }
            id = id.substringBeforeLast('-', "")
        }
        return null
    }

    fun key(modelId: String) = KnownModels.normalize(modelId).replace(Regex("[._ @]"), "-")

    /** No effort levels = nobody says how to switch it over this API, so nothing is sent. */
    private fun reasoning(efforts: String): ReasoningSpec {
        val levels = efforts.split(',').filter { it.isNotEmpty() }
        if (levels.isEmpty()) return ReasoningSpec(emptyList(), null, ReasoningWire.ALWAYS_ON)
        return ReasoningSpec(levels, listOf("medium", "high").firstOrNull { it in levels } ?: levels.first(), ReasoningWire.EFFORT)
    }

    private const val MIN_ID = 5
    private const val MIN_MODELS = 1000
}
