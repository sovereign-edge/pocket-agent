package dev.pocketagent.agent

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.CancellationException

/**
 * The approval policy and tool execution shared by every agent loop, whichever model backend drives it:
 * READ tools run without asking; unattended and sub-agent runs refuse everything else; SELF (memory/skill) writes run
 * in a watched chat; WRITE and EXTERNAL tools go to the [Approver], with "allow for this task" remembered per tool
 * unless the tool always confirms. A tool whose capability has been switched off in Settings is refused, whether that
 * happened before the call or while its approval prompt was up.
 */
class ToolGate(
    private val mode: RunMode,
    private val approver: Approver?,
    /** Asked before every tool call, so switching a capability off takes effect in a running chat. */
    private val isEnabled: (ToolGroup) -> Boolean = { true },
) {
    private val allowedForTask = mutableSetOf<String>()

    /** Call at the start of each user turn so "allow for this task" doesn't carry over. */
    fun startTask() = allowedForTask.clear()

    suspend fun execute(
        callId: String,
        tool: AgentTool?,
        requestedName: String,
        input: JsonNode,
        emit: suspend (AgentEvent) -> Unit,
    ): ToolOutput {
        if (tool == null) {
            val unknown = ToolOutput.error("Unknown tool $requestedName.")
            emit(AgentEvent.ToolResult(callId, ToolStatus.ERROR, unknown.text))
            return unknown
        }
        if (!isEnabled(tool.group)) {
            emit(AgentEvent.ToolCall(callId, tool.name, tool.name))
            return switchedOff(tool).also { emit(AgentEvent.ToolResult(callId, ToolStatus.DENIED, it.text)) }
        }
        val summary = runCatching { tool.summarize(input) }.getOrDefault(tool.name)
        emit(AgentEvent.ToolCall(callId, tool.name, summary))
        val decision = decide(tool, summary)
        val (output, status) = if (decision == ApprovalDecision.DENY) {
            ToolOutput.error(denial()) to ToolStatus.DENIED
        } else if (!isEnabled(tool.group)) {
            // Switched off while the approval prompt was up.
            switchedOff(tool) to ToolStatus.DENIED
        } else {
            if (decision == ApprovalDecision.FOR_TASK) allowedForTask += tool.name
            val result = try {
                tool.run(input)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                ToolOutput.error("${tool.name} failed: ${e.message ?: e.javaClass.simpleName}")
            }
            result to if (result.isError) ToolStatus.ERROR else ToolStatus.OK
        }
        emit(AgentEvent.ToolResult(callId, status, output.text.take(400)))
        return output
    }

    private suspend fun decide(tool: AgentTool, summary: String): ApprovalDecision = when {
        tool.risk == Risk.READ -> ApprovalDecision.ONCE
        mode != RunMode.INTERACTIVE -> ApprovalDecision.DENY
        tool.risk == Risk.SELF -> ApprovalDecision.ONCE
        !tool.alwaysConfirm && tool.name in allowedForTask -> ApprovalDecision.ONCE
        approver == null -> ApprovalDecision.DENY
        else -> approver.approve(tool, summary, allowForTask = !tool.alwaysConfirm)
    }

    private fun switchedOff(tool: AgentTool) =
        ToolOutput.error("${tool.group.label} was switched off in Settings. Tell the user; don't retry.")

    private fun denial(): String = if (mode == RunMode.INTERACTIVE) {
        "The user declined this action. Don't retry it; ask what they would like instead."
    } else {
        "Not run: nobody is present to approve actions in this run. Describe what you would do instead."
    }

    companion object {
        /** The result given to tool calls left unanswered when a turn is stopped partway through a round. */
        const val UNFINISHED = "The turn was stopped before this action finished. It may not have run."

        /** How a notice describes a rolled-back reply, depending on whether tools already ran in the turn. */
        fun removed(acted: Boolean): String =
            if (acted) "The unfinished reply was removed; the actions already taken stay in the conversation."
            else "It was removed from the conversation."
    }
}
