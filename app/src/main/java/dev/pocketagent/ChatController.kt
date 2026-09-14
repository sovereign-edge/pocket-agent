package dev.pocketagent

import dev.pocketagent.agent.AgentEvent
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.Approver
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.ToolStatus
import dev.pocketagent.device.AgentRunService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ChatItem(
    val id: Long,
    val kind: Kind,
    val text: String,
    val status: ToolStatus? = null,
    val detail: String = "",
) {
    enum class Kind { USER, ASSISTANT, THINKING, TOOL, NOTICE }
}

/** The in-app chat (API-key mode): owns the current [AgentSession] and exposes UI state. Approvals go through [ApprovalBroker]. */
class ChatController(private val app: PocketAgentApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val items = MutableStateFlow<List<ChatItem>>(emptyList())
    val running = MutableStateFlow(false)
    val finishedReplies = MutableSharedFlow<String>(extraBufferCapacity = 4)

    private var loop: AgentSession? = null
    private var sessionId: Long? = null
    private var job: Job? = null
    private var nextId = 0L
    private var currentAssistant: Long? = null
    private var currentThinking: Long? = null
    private val toolItems = HashMap<String, Long>()

    private val approver = Approver { tool, summary, allowForTask ->
        app.approvals.request(
            title = "Allow ${tool.name.replace('_', ' ')}?",
            summary = summary,
            forTaskLabel = if (allowForTask) "Allow for task" else null,
        )
    }

    fun send(text: String) {
        val message = text.trim()
        if (running.value || message.isEmpty()) return
        app.factory.setupProblem()?.let { problem ->
            add(ChatItem.Kind.NOTICE, problem)
            return
        }
        val loop = loop ?: try {
            app.factory.newSession(RunMode.INTERACTIVE, approver) { sessionId }.also { loop = it }
        } catch (e: Exception) {
            add(ChatItem.Kind.NOTICE, describeError(e))
            return
        }
        add(ChatItem.Kind.USER, message)
        currentAssistant = null
        currentThinking = null
        running.value = true
        AgentRunService.startInteractive(app)

        job = scope.launch {
            try {
                val sid = withContext(Dispatchers.IO) {
                    (sessionId ?: app.sessions.create("chat", message.take(60)).also { sessionId = it })
                        .also { app.sessions.addTurn(it, "user", message) }
                }
                val reply = loop.send(message) { event -> withContext(Dispatchers.Main) { handle(event) } }
                withContext(Dispatchers.IO) { app.sessions.addTurn(sid, "assistant", reply) }
                if (reply.isNotBlank()) finishedReplies.tryEmit(reply)
            } catch (_: CancellationException) {
                add(ChatItem.Kind.NOTICE, "Stopped.")
            } catch (e: Exception) {
                add(ChatItem.Kind.NOTICE, describeError(e))
            } finally {
                running.value = false
                AgentRunService.stopInteractive(app)
            }
        }
    }

    /** Cancelling the turn also cancels any approval it is waiting on. */
    fun stop() {
        job?.cancel()
    }

    /** Ends the session. Memory written during it shows up in the next chat's prompt. */
    fun newChat() {
        stop()
        loop = null
        sessionId = null
        toolItems.clear()
        items.value = emptyList()
    }

    private fun handle(event: AgentEvent) {
        when (event) {
            is AgentEvent.TextDelta -> {
                currentThinking = null
                currentAssistant = appendTo(currentAssistant, ChatItem.Kind.ASSISTANT, event.text)
            }
            is AgentEvent.ThinkingDelta -> currentThinking = appendTo(currentThinking, ChatItem.Kind.THINKING, event.text)
            is AgentEvent.ToolCall -> {
                currentAssistant = null
                currentThinking = null
                toolItems[event.id] = add(ChatItem.Kind.TOOL, event.name, ToolStatus.RUNNING, event.summary)
            }
            is AgentEvent.ToolResult -> toolItems[event.id]?.let { id ->
                items.update { list -> list.map { if (it.id == id) it.copy(status = event.status) else it } }
            }
            is AgentEvent.WebActivity -> {
                currentAssistant = null
                add(ChatItem.Kind.TOOL, event.detail, ToolStatus.OK)
            }
            is AgentEvent.Notice -> add(ChatItem.Kind.NOTICE, event.text)
        }
    }

    private fun appendTo(id: Long?, kind: ChatItem.Kind, text: String): Long {
        if (id == null) return add(kind, text)
        items.update { list -> list.map { if (it.id == id) it.copy(text = it.text + text) else it } }
        return id
    }

    private fun add(kind: ChatItem.Kind, text: String, status: ToolStatus? = null, detail: String = ""): Long {
        val id = nextId++
        items.update { it + ChatItem(id, kind, text, status, detail) }
        return id
    }

    private fun describeError(e: Exception): String = app.factory.provider.describeError(e)
}
