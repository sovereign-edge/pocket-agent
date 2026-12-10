package dev.pocketagent.free

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.pocketagent.agent.AgentEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** Where a backend puts the model's reasoning text. */
enum class ReasoningStyle {
    /** `reasoning_content` on the delta (DeepSeek, LM Studio, llama-server). */
    REASONING_CONTENT,

    /** `reasoning` on the delta (Ollama). */
    REASONING,

    /** Inline `<think>…</think>` inside `content` (Gemma via the Gemini API, llama-server with reasoning_format=none). */
    INLINE_TAGS,
}

/** An OpenAI-compatible Chat Completions endpoint, with the switches its quirks require. */
data class OpenAiEndpoint(
    val label: String,
    val baseUrl: String,
    val apiKey: String?,
    val model: String,
    val reasoning: ReasoningStyle,
    /** DeepSeek requires earlier `reasoning_content` to be sent back whenever tools are in the request. */
    val replayReasoningWithTools: Boolean = false,
    val supportsImages: Boolean = true,
    val extraBody: Map<String, Any> = emptyMap(),
) {
    val chatCompletionsUrl: String get() = baseUrl.trimEnd('/') + "/chat/completions"

    companion object {
        const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai/"
        const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"

        fun gemini(apiKey: String, model: String) =
            OpenAiEndpoint("Gemini API", GEMINI_BASE_URL, apiKey, model, ReasoningStyle.INLINE_TAGS)

        // DeepSeek's image input format isn't clearly documented yet, so screenshots are described in text only.
        fun deepSeek(apiKey: String, model: String) = OpenAiEndpoint(
            "DeepSeek", DEEPSEEK_BASE_URL, apiKey, model, ReasoningStyle.REASONING_CONTENT,
            replayReasoningWithTools = true, supportsImages = false,
        )

        /** Ollama: base URL like `http://100.x.y.z:11434/v1`. */
        fun ollama(baseUrl: String, model: String) = OpenAiEndpoint("Ollama", baseUrl, null, model, ReasoningStyle.REASONING)

        /** LM Studio or llama.cpp `llama-server`: base URL like `http://100.x.y.z:1234/v1`. */
        fun server(baseUrl: String, model: String, apiKey: String?) =
            OpenAiEndpoint("Server", baseUrl, apiKey, model, ReasoningStyle.REASONING_CONTENT)
    }
}

class BackendHttpException(val statusCode: Int, val body: String?) :
    IOException("HTTP $statusCode${body?.let { ": ${it.take(300)}" }.orEmpty()}")

/**
 * Splits streamed text into visible text and reasoning when the model writes reasoning inline between tags. Tags may
 * be split across chunks, so a possible partial tag at the end of a chunk is held back until the next one.
 */
class ThinkTagSplitter(private val open: String = "<think>", private val close: String = "</think>") {
    private val buffer = StringBuilder()
    private var inThink = false

    fun feed(chunk: String, onText: (String) -> Unit, onThink: (String) -> Unit) {
        buffer.append(chunk)
        while (true) {
            val tag = if (inThink) close else open
            val index = buffer.indexOf(tag)
            if (index >= 0) {
                emit(buffer.substring(0, index), onText, onThink)
                buffer.delete(0, index + tag.length)
                inThink = !inThink
                continue
            }
            val ready = buffer.length - partialTagSuffix(tag)
            if (ready > 0) {
                emit(buffer.substring(0, ready), onText, onThink)
                buffer.delete(0, ready)
            }
            return
        }
    }

    fun flush(onText: (String) -> Unit, onThink: (String) -> Unit) {
        emit(buffer.toString(), onText, onThink)
        buffer.setLength(0)
    }

    private fun emit(text: String, onText: (String) -> Unit, onThink: (String) -> Unit) {
        if (text.isEmpty()) return
        if (inThink) onThink(text) else onText(text)
    }

    /** Length of the longest suffix of the buffer that is a proper prefix of [tag]. */
    private fun partialTagSuffix(tag: String): Int {
        for (length in minOf(tag.length - 1, buffer.length) downTo 1) {
            if (buffer.endsWith(tag.substring(0, length))) return length
        }
        return 0
    }
}

/**
 * Accumulates one streamed Chat Completions response. Handles incremental tool calls keyed by `index` (OpenAI,
 * LM Studio, llama-server), whole tool calls in a single chunk (Ollama), both reasoning field names, inline think
 * tags, and trailing usage-only chunks with empty `choices`.
 */
class ChatStreamAccumulator(inlineThinkTags: Boolean) {
    val content = StringBuilder()
    val reasoning = StringBuilder()
    var finishReason: String? = null
        private set

    private class PendingCall(var id: String?, var name: String?, val arguments: StringBuilder = StringBuilder())

    private val calls = sortedMapOf<Int, PendingCall>()

    /** Where a reported `index` currently points, for servers that reuse one index for several calls. */
    private val slots = HashMap<Int, Int>()
    private val splitter = if (inlineThinkTags) ThinkTagSplitter() else null

    fun accept(chunk: JsonNode, onText: (String) -> Unit, onReasoning: (String) -> Unit) {
        val choice = chunk.path("choices").path(0)
        if (choice.isMissingNode) return
        val delta = choice.path("delta").takeUnless { it.isMissingNode } ?: choice.path("message")

        for (field in REASONING_FIELDS) {
            val piece = delta.path(field).takeIf { it.isTextual }?.asText()
            if (!piece.isNullOrEmpty()) {
                reasoning.append(piece)
                onReasoning(piece)
            }
        }

        delta.path("content").takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() }?.let { text ->
            val textSink: (String) -> Unit = { content.append(it); onText(it) }
            val thinkSink: (String) -> Unit = { reasoning.append(it); onReasoning(it) }
            splitter?.feed(text, textSink, thinkSink) ?: textSink(text)
        }

        for (call in delta.path("tool_calls")) {
            val id = call.path("id").takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() }
            val index = when {
                call.path("index").canConvertToInt() -> {
                    val reported = call.path("index").asInt()
                    var slot = slots[reported] ?: reported
                    // Some Ollama builds send every call with index 0. A new id on a slot that already has
                    // one is another call, not more of the first; later id-less deltas for that index follow it.
                    val taken = calls[slot]?.id
                    if (id != null && taken != null && taken != id) {
                        slot = calls.entries.firstOrNull { it.value.id == id }?.key ?: (calls.lastKey() + 1)
                    }
                    slots[reported] = slot
                    slot
                }
                id != null -> calls.entries.firstOrNull { it.value.id == id }?.key ?: (if (calls.isEmpty()) 0 else calls.lastKey() + 1)
                calls.isEmpty() -> 0
                else -> calls.lastKey()
            }
            val pending = calls.getOrPut(index) { PendingCall(null, null) }
            if (id != null) pending.id = id
            val function = call.path("function")
            function.path("name").takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() }?.let { pending.name = it }
            val arguments = function.path("arguments")
            when {
                arguments.isTextual -> pending.arguments.append(arguments.asText())
                arguments.isObject -> pending.arguments.append(arguments.toString())
            }
        }

        choice.path("finish_reason").takeIf { it.isTextual }?.let { finishReason = it.asText() }
    }

    fun finish(onText: (String) -> Unit, onReasoning: (String) -> Unit) {
        splitter?.flush({ content.append(it); onText(it) }, { reasoning.append(it); onReasoning(it) })
    }

    fun toolCalls(): List<ToolCallData> = calls.entries.mapIndexed { i, (_, call) ->
        ToolCallData(call.id ?: "call_$i", call.name.orEmpty(), call.arguments.toString())
    }

    private companion object {
        val REASONING_FIELDS = listOf("reasoning_content", "reasoning")
    }
}

/** A [ChatBackend] for any OpenAI-compatible server: Gemini API, DeepSeek, Ollama, LM Studio, llama-server. */
class HttpChatBackend(private val http: OkHttpClient, private val endpoint: OpenAiEndpoint) : ChatBackend {
    private val mapper = ObjectMapper()

    override val label: String get() = endpoint.label
    override val supportsImages: Boolean get() = endpoint.supportsImages
    override val replayReasoning: Boolean get() = endpoint.replayReasoningWithTools

    internal fun requestBody(request: ChatRequest): String {
        val root = mapper.createObjectNode()
        root.put("model", endpoint.model)
        root.put("stream", true)
        root.put("max_tokens", request.maxTokens)
        root.putObject("stream_options").put("include_usage", true)
        val messages = root.putArray("messages")
        messages.addObject().put("role", "system").put("content", request.systemPrompt)
        messages.addAll(request.messages)
        if (request.tools.size() > 0) root.set<JsonNode>("tools", request.tools)
        endpoint.extraBody.forEach { (key, value) -> root.set<JsonNode>(key, mapper.valueToTree(value)) }
        return mapper.writeValueAsString(root)
    }

    override suspend fun complete(request: ChatRequest, emit: suspend (AgentEvent) -> Unit): ChatTurn = coroutineScope {
        val httpRequest = Request.Builder()
            .url(endpoint.chatCompletionsUrl)
            .header("Accept", "text/event-stream")
            .apply { endpoint.apiKey?.let { header("Authorization", "Bearer $it") } }
            .post(requestBody(request).toRequestBody(JSON))
            .build()
        val call = http.newCall(httpRequest)
        // Cancelling the call is the only way to interrupt the blocking read when the user taps Stop.
        // Undispatched, so the watcher is already waiting before the first blocking call.
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw BackendHttpException(response.code, response.body?.string())
                val source = response.body?.source() ?: throw IOException("Empty response")
                val accumulator = ChatStreamAccumulator(endpoint.reasoning == ReasoningStyle.INLINE_TAGS)
                val pieces = mutableListOf<AgentEvent>()
                val onText: (String) -> Unit = { pieces += AgentEvent.TextDelta(it) }
                val onReasoning: (String) -> Unit = { pieces += AgentEvent.ThinkingDelta(it) }
                var done = false
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue // blank lines and ": keep-alive" comments
                    val data = line.substring(5).trim()
                    if (data == "[DONE]") {
                        done = true
                        break
                    }
                    if (data.isEmpty()) continue
                    val chunk = runCatching { mapper.readTree(data) }.getOrNull() ?: continue
                    chunk.path("error").takeIf { it.isObject || it.isTextual }?.let { throw BackendHttpException(response.code, it.toString()) }
                    accumulator.accept(chunk, onText, onReasoning)
                    pieces.forEach { emit(it) }
                    pieces.clear()
                }
                // A body that just stops is a dropped connection, not a reply: without [DONE] or a finish reason
                // the text may be cut short and a tool call may be missing arguments.
                if (!done && accumulator.finishReason == null) {
                    throw IOException("The connection closed before the reply was complete.")
                }
                accumulator.finish(onText, onReasoning)
                pieces.forEach { emit(it) }
                ChatTurn(accumulator.content.toString(), accumulator.reasoning.toString(), accumulator.toolCalls(), accumulator.finishReason)
            }
        } finally {
            canceller.cancel()
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
    }
}
