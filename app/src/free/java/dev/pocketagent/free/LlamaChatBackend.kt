package dev.pocketagent.free

import com.fasterxml.jackson.databind.ObjectMapper
import dev.pocketagent.agent.AgentEvent
import dev.pocketagent.llama.LlamaEngine
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Runs the agent on the phone with llama.cpp. The model is loaded lazily and generation happens on one dedicated
 * thread (a llama context isn't thread-safe); deltas reach the UI through a channel, and cancelling the coroutine
 * stops the native loop.
 */
class LlamaChatBackend(
    private val engineProvider: () -> LlamaEngine,
    private val model: CatalogModel,
) : ChatBackend {
    private val mapper = ObjectMapper()

    override val label: String get() = "On-device (${model.displayName})"
    override val supportsImages: Boolean = false
    override val replayReasoning: Boolean = false

    override suspend fun complete(request: ChatRequest, emit: suspend (AgentEvent) -> Unit): ChatTurn = coroutineScope {
        val messages = mapper.createArrayNode().apply {
            addObject().put("role", "system").put("content", request.systemPrompt)
            addAll(request.messages)
        }
        val sampling = model.sampling ?: SamplingDefaults(temperature = 0.7f, topP = 0.9f, topK = 40)
        val options = LlamaEngine.GenerateOptions(
            maxTokens = request.maxTokens,
            enableThinking = sampling.thinking,
            temperature = sampling.temperature,
            topP = sampling.topP,
            topK = sampling.topK,
            minP = sampling.minP,
            presencePenalty = sampling.presencePenalty,
        )

        if (model.sizeClass == SizeClass.PHONE && !loadedOnce) emit(AgentEvent.Notice("Loading ${model.displayName}…"))
        val engine = withContext(GENERATE_THREAD) { engineProvider() }
        loadedOnce = true

        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        val forwarder = launch { for (event in events) emit(event) }
        var finished = false
        // Undispatched, so the watcher is already waiting before the first blocking call.
        val canceller = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished) engine.cancel()
            }
        }
        val resultJson = try {
            withContext(GENERATE_THREAD) {
                engine.generate(mapper.writeValueAsString(messages), mapper.writeValueAsString(request.tools), options) { content, reasoning ->
                    if (reasoning.isNotEmpty()) events.trySend(AgentEvent.ThinkingDelta(reasoning))
                    if (content.isNotEmpty()) events.trySend(AgentEvent.TextDelta(content))
                }
            }
        } finally {
            finished = true
            canceller.cancel()
            events.close()
        }
        forwarder.join()

        val result = mapper.readTree(resultJson)
        val calls = result.path("tool_calls").mapIndexed { i, call ->
            ToolCallData(
                id = call.path("id").asText().ifEmpty { "call_$i" },
                name = call.path("name").asText(),
                arguments = call.path("arguments").asText().ifEmpty { "{}" },
            )
        }
        ChatTurn(
            content = result.path("content").asText(),
            reasoning = result.path("reasoning_content").asText(),
            toolCalls = calls,
            finishReason = result.path("finish_reason").asText().ifEmpty { null },
        )
    }

    private companion object {
        @Volatile
        var loadedOnce = false

        /** One thread for every engine: loading and generation never overlap, and a llama context stays on one thread. */
        val GENERATE_THREAD = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "llama-generate").apply { priority = Thread.MAX_PRIORITY }
        }.asCoroutineDispatcher()
    }
}
