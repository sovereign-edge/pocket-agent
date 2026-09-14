package dev.pocketagent.agent

sealed interface AgentEvent {
    data class TextDelta(val text: String) : AgentEvent
    data class ThinkingDelta(val text: String) : AgentEvent
    data class ToolCall(val id: String, val name: String, val summary: String) : AgentEvent
    data class ToolResult(val id: String, val status: ToolStatus, val preview: String) : AgentEvent
    data class WebActivity(val detail: String) : AgentEvent
    data class Notice(val text: String) : AgentEvent
}

enum class ToolStatus { RUNNING, OK, ERROR, DENIED }

fun interface Approver {
    suspend fun approve(tool: AgentTool, summary: String, allowForTask: Boolean): ApprovalDecision
}

/** One conversation with a model. Each flavor's agent loop implements it. */
interface AgentSession {
    /** Sends one user message and runs the agent until it finishes. Returns the final reply text. */
    suspend fun send(text: String, images: List<ByteArray> = emptyList(), emit: suspend (AgentEvent) -> Unit): String
}

/**
 * What a build flavor supplies: how to reach a model. The `claude` flavor talks to the Claude API; the `free` flavor
 * runs open-weight models on the phone, on the user's own server, or on a hosted API. Tools, memory, approvals and
 * automations are shared.
 */
interface ModelProvider {
    /** Null when the agent can run; otherwise a short instruction for the user, shown in chat and on Settings. */
    fun setupProblem(): String?

    /** Tool groups this provider may not use, e.g. when a service's terms forbid sending personal data. */
    fun blockedToolGroups(): Set<ToolGroup> = emptySet()

    /** Client-side tools this provider adds, e.g. a web fetch tool when the model has no server-side web tools. */
    fun extraTools(mode: RunMode): List<AgentTool> = emptyList()

    fun newSession(mode: RunMode, systemPrompt: String, tools: List<AgentTool>, webEnabled: Boolean, approver: Approver?): AgentSession

    /** A user-facing explanation for a failure that escaped a session. */
    fun describeError(e: Exception): String = "Error: ${e.message ?: e.javaClass.simpleName}"

    /** Drops cached clients or loaded models so the next session picks up new settings. */
    fun reset()

    /** Deletes everything the provider stores beyond shared app data (choices, downloaded models). */
    fun wipe() = reset()
}
