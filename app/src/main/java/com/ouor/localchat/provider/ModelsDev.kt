package com.ouor.localchat.provider

import com.ouor.localchat.core.AppJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream

/** Turns models.dev's api.json into the short list [ModelCatalog] reads: one line per model, whoever serves it. */
internal object ModelsDev {

    const val URL = "https://models.dev/api.json"

    @Serializable
    private class Provider(val models: Map<String, Model> = emptyMap())

    @Serializable
    private class Model(
        val modalities: Modalities = Modalities(),
        val limit: Limit = Limit(),
        @SerialName("tool_call") val tools: Boolean = false,
        val reasoning: Boolean = false,
        @SerialName("reasoning_options") val reasoningOptions: List<ReasoningOption> = emptyList(),
        @SerialName("canonical_model_id") val canonicalId: String? = null,
    ) {
        val efforts get() = reasoningOptions.firstOrNull { it.type == "effort" }?.values.orEmpty()
            .filter { !it.isNullOrEmpty() && it != "none" }.joinToString(",")
    }

    @Serializable
    private class Modalities(val input: List<String> = emptyList(), val output: List<String> = emptyList())

    @Serializable
    private class Limit(val context: Long = 0, val output: Long = 0)

    @Serializable
    private class ReasoningOption(val type: String? = null, val values: List<String?> = emptyList())

    private val json = Json(AppJson) { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }

    @OptIn(ExperimentalSerializationApi::class)
    fun toTsv(api: InputStream): String {
        val groups = sortedMapOf<String, MutableList<Pair<String, Model>>>()
        for ((provider, p) in json.decodeFromStream<Map<String, Provider>>(api)) {
            for ((id, m) in p.models) {
                val key = ModelCatalog.key(id)
                if (key.isNotEmpty() && "text" in m.modalities.output) groups.getOrPut(key) { mutableListOf() } += provider to m
            }
        }
        return buildString {
            append("# Made by ModelsDev.kt from https://models.dev (MIT License, Copyright (c) 2025 models.dev)\n")
            append("# id, t=tools i=images r=reasoning, context tokens, output tokens, reasoning efforts\n")
            for ((key, entries) in groups) append(line(key, entries)).append('\n')
        }
    }

    private fun line(key: String, entries: List<Pair<String, Model>>): String {
        // The maker's own entry when there is one, else what most providers say.
        val makers = entries.mapNotNull { it.second.canonicalId?.substringBefore('/') }.toSet()
        val models = entries.filter { it.first in makers }.ifEmpty { entries }.map { it.second }
        fun most(has: (Model) -> Boolean) = models.count(has) * 2 >= models.size
        val reasons = most { it.reasoning }
        val flags = (if (most { it.tools }) "t" else "") + (if (most { "image" in it.modalities.input }) "i" else "") + (if (reasons) "r" else "")
        return listOf(
            key, flags,
            common(models.map { it.limit.context }.filter { it > 0 }) ?: "",
            common(models.map { it.limit.output }.filter { it > 0 }) ?: "",
            if (reasons) common(models.map { it.efforts }.filter { it.isNotEmpty() }) ?: "" else "",
        ).joinToString("\t")
    }

    private fun <T : Any> common(values: List<T>): T? = values.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
}
