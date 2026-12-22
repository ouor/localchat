package com.ouor.localchat.llm

import com.ouor.localchat.core.model.Usage
import com.ouor.localchat.llm.wire.ChatChunk
import com.ouor.localchat.llm.wire.ChatRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** OpenAI Chat Completions compatible client (architecture 4). */
@Singleton
class ChatCompletionsClient internal constructor(
    private val http: OkHttpClient,
    private val json: Json,
    firstByteTimeoutMs: Long,
) {
    @Inject constructor(http: OkHttpClient, json: Json) : this(http, json, FIRST_BYTE_TIMEOUT_MS)

    /**
     * U-6: a slow local model can take minutes on the prompt before its first byte. Only that wait is
     * long; once headers arrive the client's read timeout bounds silence between chunks again.
     */
    private val chatHttp = http.newBuilder().addInterceptor { chain ->
        chain.withReadTimeout(firstByteTimeoutMs.toInt(), TimeUnit.MILLISECONDS).proceed(chain.request()).also {
            it.body.source().timeout().timeout(http.readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        }
    }.build()

    /** M-2: chat URLs that asked for `max_completion_tokens` (OpenAI o-series, gpt-5); memory only. */
    private val completionTokensUrls = ConcurrentHashMap.newKeySet<String>()

    /** R7: per chat URL and model, the option values ("reasoning_effort=max") it refused; memory only. */
    private val refusedOptions = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * Streams one completion, retrying per [LlmTarget.maxRetries] until the first content delta.
     * Emits exactly one terminal event ([LlmEvent.Finished] or [LlmEvent.Failed]). Cancellation is
     * coroutine cancellation and closes the socket immediately.
     */
    fun stream(target: LlmTarget, request: ChatRequest): Flow<LlmEvent> = flow {
        val url = target.url("chat/completions")
            ?: return@flow emit(LlmEvent.Failed(LlmError.Config(target.urlProblem()), partial = false))
        val maxRetries = target.maxRetries.coerceIn(0, 10)
        val refused = refusedOptions.getOrPut("$url ${request.model}") { ConcurrentHashMap.newKeySet() }
        var body = Relax.without(request.copy(stream = true), refused)
        val dropped = mutableSetOf<String>()
        var fallback: Relax.Fallback? = null
        var fallbacks: Iterator<Relax.Fallback>? = null
        var rejection: LlmError? = null
        var renamed = false
        var attempt = 0
        while (true) {
            val failure = attemptOnce(url, target.apiKey, body, url.toString() in completionTokensUrls)
            if (failure == null) {
                refused += dropped + fallback?.options.orEmpty()
                return@flow
            }
            if (!failure.partial && !renamed && body.maxTokens != null && asksForCompletionTokens(failure.error)) {
                // M-2: same limit under the field the server named; later requests use it from the start.
                completionTokensUrls += url.toString()
                renamed = true
                continue
            }
            // R7: servers disagree on every optional field, so a refused request is sent again with less in it:
            // first without what the error names, then without each optional group. An answer beats a setting.
            if (!failure.partial) {
                val named = if (fallbacks == null) Relax.named(body, failure.error) else null
                if (named != null) {
                    rejection = rejection ?: failure.error
                    dropped += named.options
                    body = named.request
                    log.warning("request refused; retrying without ${named.what}")
                    continue
                }
                if (failure.error is LlmError.BadRequest) {
                    rejection = rejection ?: failure.error
                    val left = fallbacks ?: Relax.fallbacks(body, failure.error).iterator().also { fallbacks = it }
                    if (left.hasNext()) {
                        val next = left.next()
                        // Fallbacks are alternatives, not a chain: only the one that works is remembered.
                        fallback = next
                        body = next.request
                        log.warning("request refused; retrying without ${next.what}")
                        continue
                    }
                }
            }
            if (failure.partial || !RetryPolicy.isRetryable(failure.error) || attempt >= maxRetries) {
                // The first refusal is about the request the user asked for; later ones are about our cut-down copies.
                val error = rejection?.takeIf { failure.error is LlmError.BadRequest } ?: failure.error
                return@flow emit(LlmEvent.Failed(error.withKey(target.apiKey), failure.partial))
            }
            attempt++
            val wait = RetryPolicy.delayMs(attempt, failure.retryAfterMs)
            emit(LlmEvent.Retrying(attempt, maxRetries, wait))
            delay(wait)
        }
    }

    /** Non-streaming use (titles, summaries); collects [stream] internally. Refusal text is not included. */
    suspend fun complete(target: LlmTarget, request: ChatRequest): LlmResult {
        val text = StringBuilder()
        var result: LlmResult = LlmResult.Failed(LlmError.Protocol("no terminal event"))
        stream(target, request).collect { e ->
            when (e) {
                is LlmEvent.TextDelta -> text.append(e.text)
                is LlmEvent.Finished -> result = LlmResult.Ok(text.toString(), e.finishReason, e.usage)
                is LlmEvent.Failed -> result = LlmResult.Failed(e.error)
                else -> Unit
            }
        }
        return result
    }

    /** `GET {baseUrl}/models`, entries returned as-is so extension fields survive. Throws [LlmException]. */
    suspend fun listModels(target: LlmTarget): List<JsonObject> {
        val url = target.url("models") ?: throw LlmException(LlmError.Config(target.urlProblem()))
        val request = Request.Builder().url(url).auth(target.apiKey).get()
        val (code, body) = try {
            // The Claude API's /models is outside its OpenAI layer and wants this header. Only when asked for:
            // OpenRouter answers it with a short list of Claude Code ids instead of its models.
            http.newCall(request.build()).await().let { first ->
                if (first.first !in 400..499 || "anthropic-version" !in first.second) first
                else http.newCall(request.header("anthropic-version", "2023-06-01").build()).await()
            }
        } catch (e: IOException) {
            throw LlmException(ErrorClassifier.classify(e))
        }
        if (code !in 200..299) throw LlmException(ErrorClassifier.classify(code, body).withKey(target.apiKey))
        return runCatching {
            val list = json.parseToJsonElement(body)
            (list as? JsonArray ?: list.jsonObject.getValue("data").jsonArray).map { it.jsonObject } // Together sends a bare array
        }
            .getOrElse { throw LlmException(LlmError.Protocol("unexpected /models body")) }
    }

    /** One HTTP attempt. Emits deltas and, on success, the terminal events; returns null then. */
    private suspend fun FlowCollector<LlmEvent>.attemptOnce(url: HttpUrl, apiKey: String?, body: ChatRequest, completionTokens: Boolean): Failure? {
        val asm = StreamAssembler()
        var failure: Failure? = null
        var done = false
        val request = Request.Builder().url(url).auth(apiKey)
            .post(encode(body, completionTokens).toRequestBody(JSON))
            .build()
        chatHttp.sseData(request)
            .transformWhile { data ->
                if (data.trim() == "[DONE]") {
                    done = true
                    return@transformWhile false
                }
                val chunk = ChatChunk.read(json, data)
                when {
                    chunk == null -> failure = Failure(LlmError.Protocol("unreadable chunk"), asm.hasContent)
                    chunk.error != null -> failure = Failure(ErrorClassifier.classifyStreamError(chunk.error), asm.hasContent)
                    else -> asm.accept(chunk).forEach { emit(it) }
                }
                failure == null
            }
            .catch { e ->
                val retryAfter = (e as? HttpStatusException)?.retryAfter
                failure = Failure(
                    ErrorClassifier.classify(e),
                    partial = e !is HttpStatusException && asm.hasContent,
                    retryAfterMs = RetryPolicy.parseRetryAfter(retryAfter, System.currentTimeMillis()),
                )
            }
            .collect { emit(it) }
        failure?.let { return it }

        asm.flush().forEach { emit(it) }
        val finish = asm.finishReason
        return when {
            // EOF with neither finish_reason nor [DONE]: the connection broke.
            finish == null && !done -> Failure(LlmError.Network, asm.hasContent)
            !asm.hasAnswer && finish != "length" && finish != "content_filter" ->
                Failure(LlmError.EmptyResponse, asm.hasContent)
            else -> {
                asm.toolCalls().takeIf { it.isNotEmpty() }?.let { emit(LlmEvent.ToolCallsReady(it)) }
                emit(LlmEvent.Finished(finish, asm.usage))
                null
            }
        }
    }

    /** [completionTokens]: `max_tokens` goes out as `max_completion_tokens` (M-2). */
    private fun encode(body: ChatRequest, completionTokens: Boolean): String {
        if (!completionTokens || body.maxTokens == null) return json.encodeToString(ChatRequest.serializer(), body)
        val obj = json.encodeToJsonElement(ChatRequest.serializer(), body).jsonObject
        return JsonObject(obj.mapKeys { if (it.key == "max_tokens") "max_completion_tokens" else it.key }).toString()
    }

    /** M-2: a 400 that rejects `max_tokens` and points at `max_completion_tokens` instead. */
    private fun asksForCompletionTokens(error: LlmError): Boolean {
        val message = (error as? LlmError.BadRequest)?.serverMessage ?: return false
        return Relax.quoted(message, "max_tokens") && "max_completion_tokens" in message
    }

    private class Failure(val error: LlmError, val partial: Boolean, val retryAfterMs: Long? = null)

    private companion object {
        val JSON = "application/json".toMediaType()
        const val FIRST_BYTE_TIMEOUT_MS = 10 * 60_000L
        val log: java.util.logging.Logger = java.util.logging.Logger.getLogger("localchat")
    }
}

private fun Request.Builder.auth(apiKey: String?) =
    apply { if (!apiKey.isNullOrBlank()) header("Authorization", "Bearer $apiKey") }

/** `{baseUrl}/{path}`, or null when the URL is unusable or http is not allowed (SEC-5). */
internal fun LlmTarget.url(path: String): HttpUrl? {
    val base = baseUrl.trim().toHttpUrlOrNull() ?: return null
    if (!base.isHttps && !allowHttp) return null
    return base.newBuilder().addPathSegments(path).build()
}

internal fun LlmTarget.urlProblem(): String =
    if (baseUrl.trim().toHttpUrlOrNull()?.isHttps == false && !allowHttp) "http not allowed for this endpoint" else "invalid base URL"

/** Status and body text of a plain call, cancelling the call when the coroutine is cancelled. */
private suspend fun Call.await(): Pair<Int, String> = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) {
            val result = runCatching { response.use { it.code to it.body.string() } }
            result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
        }
    })
}

/** Where to send a request. http base URLs are refused unless [allowHttp] (SEC-5). */
data class LlmTarget(
    val baseUrl: String,
    val apiKey: String?,
    val maxRetries: Int,
    val allowHttp: Boolean,
) {
    override fun toString() = "LlmTarget(baseUrl=$baseUrl, apiKey=${if (apiKey == null) "none" else "****"})"
}

sealed interface LlmEvent {
    /** [field] is the wire field name ("reasoning_content", "reasoning", or "think_tag"). */
    data class ReasoningDelta(val text: String, val field: String) : LlmEvent
    data class TextDelta(val text: String) : LlmEvent
    data class RefusalDelta(val text: String) : LlmEvent

    /** Emitted once, after assembly, in index order. */
    data class ToolCallsReady(val calls: List<ToolCallRequest>) : LlmEvent
    data class Retrying(val attempt: Int, val max: Int, val delayMs: Long) : LlmEvent

    /** Terminal. */
    data class Finished(val finishReason: String?, val usage: Usage?) : LlmEvent

    /** Terminal. [partial] = content had already arrived (never retried). */
    data class Failed(val error: LlmError, val partial: Boolean) : LlmEvent
}

/** [argumentsJson] is raw text from the model; it may be invalid JSON (the tool reports that back). */
data class ToolCallRequest(val id: String, val name: String, val argumentsJson: String)

sealed interface LlmResult {
    data class Ok(val text: String, val finishReason: String?, val usage: Usage?) : LlmResult
    data class Failed(val error: LlmError) : LlmResult
}
