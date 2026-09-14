package dev.pocketagent.free

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import dev.pocketagent.agent.AgentEvent
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentTool
import dev.pocketagent.agent.Approver
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.ToolGate
import dev.pocketagent.agent.ToolOutput
import dev.pocketagent.agent.ToolStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Base64

data class ToolCallData(val id: String, val name: String, val arguments: String)

/** What the loop sends to a backend: the system prompt plus history and tools in OpenAI Chat Completions shape. */
data class ChatRequest(val systemPrompt: String, val messages: ArrayNode, val tools: ArrayNode, val maxTokens: Int)

/** One model turn, already split into visible text, reasoning and tool calls. */
data class ChatTurn(val content: String, val reasoning: String, val toolCalls: List<ToolCallData>, val finishReason: String?)

/** A model the free flavor can talk to: an OpenAI-compatible HTTP server, or llama.cpp on the phone. */
interface ChatBackend {
    val label: String
    val supportsImages: Boolean

    /** Whether earlier reasoning must be sent back in assistant history messages (DeepSeek with tools). */
    val replayReasoning: Boolean

    /** Streams one model turn, emitting text and reasoning deltas as they arrive. */
    suspend fun complete(request: ChatRequest, emit: suspend (AgentEvent) -> Unit): ChatTurn
}

/**
 * The free flavor's agent loop, shared by every [ChatBackend]: runs a turn, executes requested tools through the
 * same [ToolGate] approval policy as the Claude loop, and repeats until the model answers without tools. A turn that
 * can't finish cleanly is rolled back so history never ends on an unanswered tool call.
 */
class ChatAgentLoop(
    private val backend: ChatBackend,
    private val systemPrompt: String,
    tools: List<AgentTool>,
    mode: RunMode,
    approver: Approver?,
    private val maxTokens: Int = 8192,
) : AgentSession {
    private val mapper = ObjectMapper()
    private val history = mutableListOf<ObjectNode>()
    private val byName = tools.associateBy { it.name }
    private val gate = ToolGate(mode, approver)

    // Sorted and built once so the prompt prefix stays byte-identical, which lets servers and llama.cpp reuse their cache.
    private val apiTools: ArrayNode = mapper.createArrayNode().apply {
        tools.sortedBy { it.name }.forEach { tool ->
            addObject().put("type", "function").putObject("function").apply {
                put("name", tool.name)
                put("description", tool.description)
                putObject("parameters").apply {
                    put("type", "object")
                    set<JsonNode>("properties", mapper.valueToTree(tool.properties))
                    set<JsonNode>("required", mapper.valueToTree(tool.required))
                }
            }
        }
    }

    override suspend fun send(text: String, images: List<ByteArray>, emit: suspend (AgentEvent) -> Unit): String =
        withContext(Dispatchers.IO) {
            val mark = history.size
            history += userMessage(text, if (backend.supportsImages) images else emptyList())
            gate.startTask()
            try {
                for (step in 0 until MAX_STEPS) {
                    ensureActive()
                    val request = ChatRequest(systemPrompt, mapper.createArrayNode().addAll(history), apiTools, maxTokens)
                    val turn = backend.complete(request, emit)
                    val reply = turn.content.trim()
                    when {
                        turn.toolCalls.isNotEmpty() -> {
                            history += assistantMessage(turn)
                            runTools(turn.toolCalls, emit)
                        }
                        turn.finishReason == "length" -> {
                            rollback(mark)
                            emit(AgentEvent.Notice("The reply hit the length limit and was removed from the conversation. Try asking for less at once."))
                            return@withContext reply
                        }
                        turn.finishReason == "content_filter" -> {
                            rollback(mark)
                            emit(AgentEvent.Notice("The model's provider blocked this reply. It was removed from the conversation."))
                            return@withContext ""
                        }
                        else -> {
                            history += assistantMessage(turn)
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

    internal fun historyForTest(): List<ObjectNode> = history.toList()

    private suspend fun runTools(calls: List<ToolCallData>, emit: suspend (AgentEvent) -> Unit) {
        val images = mutableListOf<Pair<String, ByteArray>>()
        for (call in calls) {
            val input = runCatching { mapper.readTree(call.arguments.ifBlank { "{}" }) }.getOrNull()
            val output = if (input == null || !input.isObject) {
                ToolOutput.error("The arguments for ${call.name} were not a valid JSON object. Call the tool again with valid JSON.")
                    .also { emit(AgentEvent.ToolResult(call.id, ToolStatus.ERROR, it.text)) }
            } else {
                gate.execute(call.id, byName[call.name], call.name, input, emit)
            }
            var text = output.text.ifEmpty { "(no output)" }
            output.imageJpeg?.let { jpeg ->
                if (backend.supportsImages) {
                    images += call.name to jpeg
                    text += "\n(The image is attached in the next message.)"
                } else {
                    text += "\n(An image was captured, but this model can't see images. Use read_screen for the screen's text instead.)"
                }
            }
            history += mapper.createObjectNode().put("role", "tool").put("tool_call_id", call.id).put("content", text)
        }
        // Tool messages must carry string content on every backend, so images follow as a user message.
        if (images.isNotEmpty()) {
            history += userMessage("Images returned by ${images.joinToString { it.first }}.", images.map { it.second })
        }
    }

    private fun userMessage(text: String, images: List<ByteArray>): ObjectNode {
        val message = mapper.createObjectNode().put("role", "user")
        if (images.isEmpty()) {
            message.put("content", text)
        } else {
            val parts = message.putArray("content")
            images.forEach { jpeg ->
                parts.addObject().put("type", "image_url").putObject("image_url")
                    .put("url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg))
            }
            parts.addObject().put("type", "text").put("text", text)
        }
        return message
    }

    private fun assistantMessage(turn: ChatTurn): ObjectNode {
        val message = mapper.createObjectNode().put("role", "assistant")
        if (turn.content.isEmpty() && turn.toolCalls.isNotEmpty()) message.putNull("content") else message.put("content", turn.content)
        if (backend.replayReasoning && turn.reasoning.isNotEmpty()) message.put("reasoning_content", turn.reasoning)
        if (turn.toolCalls.isNotEmpty()) {
            val array = message.putArray("tool_calls")
            turn.toolCalls.forEach { call ->
                array.addObject().put("id", call.id).put("type", "function").putObject("function")
                    .put("name", call.name).put("arguments", call.arguments.ifBlank { "{}" })
            }
        }
        return message
    }

    private fun rollback(mark: Int) {
        while (history.size > mark) history.removeAt(history.lastIndex)
    }

    private companion object {
        const val MAX_STEPS = 40
    }
}
