package dev.pocketagent.agent

import android.util.Base64
import com.anthropic.client.AnthropicClient
import com.anthropic.core.JsonValue
import com.anthropic.helpers.BetaMessageAccumulator
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlock
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaMessage
import com.anthropic.models.beta.messages.BetaMessageParam
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaServerToolUseBlock
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive
import com.anthropic.models.beta.messages.BetaTool
import com.anthropic.models.beta.messages.BetaToolResultBlockParam
import com.anthropic.models.beta.messages.BetaToolUseBlock
import com.anthropic.models.beta.messages.BetaWebFetchTool20260209
import com.anthropic.models.beta.messages.BetaWebSearchTool20260209
import com.anthropic.models.beta.messages.MessageCreateParams
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.jvm.optionals.getOrNull

/**
 * The Claude agent loop: streams a turn, runs client tools through the shared [ToolGate], and repeats until Claude
 * ends its turn. History is append-only; a turn that can't be completed cleanly (refusal, cancellation, error, length
 * limit) is rolled back as a whole so the conversation is never left with an unanswered tool call.
 */
class AgentLoop(
    private val client: AnthropicClient,
    private val model: String,
    private val effort: String,
    private val systemPrompt: String,
    tools: List<AgentTool>,
    private val webTools: Boolean,
    mode: RunMode,
    approver: Approver?,
) : AgentSession {
    private val history = mutableListOf<BetaMessageParam>()
    private val byName = tools.associateBy { it.name }
    private val gate = ToolGate(mode, approver)
    private val mapper = ObjectMapper()

    // Sorted so the tool block of the prompt is byte-identical on every request and stays cached.
    private val apiTools: List<BetaTool> = tools.sortedBy { it.name }.map { tool ->
        BetaTool.builder()
            .name(tool.name)
            .description(tool.description)
            .inputSchema(
                BetaTool.InputSchema.builder()
                    .properties(
                        BetaTool.InputSchema.Properties.builder()
                            .apply { tool.properties.forEach { (key, schema) -> putAdditionalProperty(key, JsonValue.from(schema)) } }
                            .build()
                    )
                    .required(tool.required)
                    .build()
            )
            .build()
    }

    override suspend fun send(text: String, images: List<ByteArray>, emit: suspend (AgentEvent) -> Unit): String =
        withContext(Dispatchers.IO) {
            val mark = history.size
            val blocks = images.map { BetaContentBlockParam.ofImage(jpegBlock(it)) } + BetaContentBlockParam.ofText(text)
            history += userMessage(blocks)
            gate.startTask()
            try {
                for (step in 0 until MAX_STEPS) {
                    ensureActive()
                    val message = streamOnce(emit)
                    val content = echoable(message.content())
                    val reply = content.mapNotNull { it.text().getOrNull()?.text() }.joinToString("")
                    when (message.stopReason().getOrNull()) {
                        BetaStopReason.TOOL_USE -> {
                            history += assistantMessage(content)
                            val results = runTools(content.mapNotNull { it.toolUse().getOrNull() }, emit)
                            history += userMessage(results)
                        }
                        BetaStopReason.PAUSE_TURN -> history += assistantMessage(content)
                        BetaStopReason.REFUSAL -> {
                            rollback(mark)
                            val category = message.stopDetails().getOrNull()?.category()?.getOrNull()?.toString()
                            emit(AgentEvent.Notice("Claude declined this request${category?.let { " ($it)" }.orEmpty()}. It was removed from the conversation."))
                            return@withContext ""
                        }
                        BetaStopReason.MAX_TOKENS -> {
                            rollback(mark)
                            emit(AgentEvent.Notice("The reply hit the length limit and was removed from the conversation. Try asking for less at once."))
                            return@withContext reply
                        }
                        BetaStopReason.MODEL_CONTEXT_WINDOW_EXCEEDED -> {
                            rollback(mark)
                            emit(AgentEvent.Notice("This chat is too long. Start a new chat; memory and past-chat search carry context over."))
                            return@withContext ""
                        }
                        else -> {
                            history += assistantMessage(content)
                            return@withContext reply
                        }
                    }
                }
                rollback(mark)
                emit(AgentEvent.Notice("Stopped after $MAX_STEPS steps without finishing."))
                ""
            } catch (t: Throwable) {
                rollback(mark)
                throw t
            }
        }

    private fun rollback(mark: Int) {
        while (history.size > mark) history.removeAt(history.lastIndex)
    }

    /** The request for the next turn. Internal so tests can check its wire shape without network access. */
    internal fun buildParams(): MessageCreateParams =
        MessageCreateParams.builder()
            .model(model)
            .maxTokens(MAX_TOKENS)
            .systemOfBetaTextBlockParams(listOf(BetaTextBlockParam.builder().text(systemPrompt).build()))
            .messages(history.toList())
            .thinking(BetaThinkingConfigAdaptive.builder().display(BetaThinkingConfigAdaptive.Display.SUMMARIZED).build())
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(effort)).build())
            .cacheControl(BetaCacheControlEphemeral.builder().build())
            // Server-side refusal fallbacks: if the model declines, the API continues on a fallback model in the same call.
            .addBeta(FALLBACK_BETA)
            .fallbacksDefault()
            .apply {
                apiTools.forEach { addTool(it) }
                if (webTools) {
                    addTool(BetaWebSearchTool20260209.builder().build())
                    addTool(BetaWebFetchTool20260209.builder().build())
                }
            }
            .build()

    /** Test hook: seeds the conversation as if [text] had been sent. */
    internal fun appendUserTextForTest(text: String) {
        history += userMessage(listOf(BetaContentBlockParam.ofText(text)))
    }

    private suspend fun streamOnce(emit: suspend (AgentEvent) -> Unit): BetaMessage {
        val params = buildParams()
        val accumulator = BetaMessageAccumulator.create()
        val response = client.beta().messages().createStreaming(params)
        coroutineScope {
            // Closing the response is the only way to interrupt the blocking read when the user taps Stop.
            val closer = launch {
                try {
                    awaitCancellation()
                } finally {
                    response.close()
                }
            }
            try {
                response.use { stream ->
                    val events = stream.stream().iterator()
                    while (events.hasNext()) {
                        val event = events.next()
                        accumulator.accumulate(event)
                        event.contentBlockStart().getOrNull()?.contentBlock()?.let { block ->
                            block.serverToolUse().getOrNull()?.let { emit(AgentEvent.WebActivity(describe(it))) }
                            block.fallback().getOrNull()?.let {
                                emit(AgentEvent.Notice("The first model declined; continuing on ${it.to().model()}."))
                            }
                        }
                        event.contentBlockDelta().getOrNull()?.delta()?.let { delta ->
                            delta.text().getOrNull()?.let { emit(AgentEvent.TextDelta(it.text())) }
                            delta.thinking().getOrNull()?.let { emit(AgentEvent.ThinkingDelta(it.thinking())) }
                        }
                    }
                }
            } finally {
                closer.cancel()
            }
        }
        return accumulator.message()
    }

    /**
     * After a mid-output fallback, the API asks callers to drop non-text blocks produced before the last switch point
     * (thinking, tool calls, unpaired server tool calls). Tool calls from the declined attempt are never executed.
     */
    private fun echoable(blocks: List<BetaContentBlock>): List<BetaContentBlock> {
        val lastFallback = blocks.indexOfLast { it.isFallback() }
        if (lastFallback < 0) return blocks
        val answeredServerCalls = blocks.filter { !it.isToolUse() }.mapNotNull { it.toolUseId().getOrNull() }.toSet()
        return blocks.filterIndexed { index, block ->
            when {
                index > lastFallback -> true
                index == lastFallback -> false
                block.isText() -> true
                block.isServerToolUse() -> block.serverToolUse().get().id() in answeredServerCalls
                block.toolUseId().isPresent && !block.isToolUse() -> true
                else -> false
            }
        }
    }

    private suspend fun runTools(uses: List<BetaToolUseBlock>, emit: suspend (AgentEvent) -> Unit): List<BetaContentBlockParam> =
        uses.map { use ->
            val input: JsonNode = runCatching { use._input().convert(JsonNode::class.java) }.getOrNull() ?: mapper.createObjectNode()
            val output = gate.execute(use.id(), byName[use.name()], use.name(), input, emit)
            BetaContentBlockParam.ofToolResult(toolResult(use.id(), output))
        }

    private fun toolResult(id: String, output: ToolOutput): BetaToolResultBlockParam {
        val blocks = buildList {
            add(BetaToolResultBlockParam.Content.Block.ofText(output.text.ifEmpty { "(no output)" }))
            output.imageJpeg?.let { add(BetaToolResultBlockParam.Content.Block.ofImage(jpegBlock(it))) }
        }
        return BetaToolResultBlockParam.builder().toolUseId(id).contentOfBlocks(blocks).isError(output.isError).build()
    }

    private fun describe(block: BetaServerToolUseBlock): String = when (block.name()) {
        BetaServerToolUseBlock.Name.WEB_SEARCH -> "Searching the web"
        BetaServerToolUseBlock.Name.WEB_FETCH -> "Reading a web page"
        else -> "Using ${block.name()}"
    }

    private fun jpegBlock(bytes: ByteArray): BetaImageBlockParam = BetaImageBlockParam.builder()
        .source(
            BetaBase64ImageSource.builder()
                .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
                .data(Base64.encodeToString(bytes, Base64.NO_WRAP))
                .build()
        )
        .build()

    private fun userMessage(blocks: List<BetaContentBlockParam>) =
        BetaMessageParam.builder().role(BetaMessageParam.Role.USER).contentOfBetaContentBlockParams(blocks).build()

    private fun assistantMessage(blocks: List<BetaContentBlock>) =
        BetaMessageParam.builder().role(BetaMessageParam.Role.ASSISTANT).contentOfBetaContentBlockParams(blocks.map { it.toParam() }).build()

    private companion object {
        const val MAX_STEPS = 80
        const val MAX_TOKENS = 64_000L
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"
    }
}
