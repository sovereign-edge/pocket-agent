package dev.pocketagent.agent

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.CancellationException

/**
 * The approval policy and tool execution shared by every agent loop, whichever model backend drives it:
 * READ tools run without asking; unattended and sub-agent runs refuse everything else; SELF (memory/skill) writes run
 * in a watched chat; WRITE and EXTERNAL tools go to the [Approver], with "allow for this task" remembered per tool
 * unless the tool always confirms.
 */
class ToolGate(private val mode: RunMode, private val approver: Approver?) {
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
        val summary = runCatching { tool.summarize(input) }.getOrDefault(tool.name)
        emit(AgentEvent.ToolCall(callId, tool.name, summary))
        val decision = decide(tool, summary)
        val (output, status) = if (decision == ApprovalDecision.DENY) {
            ToolOutput.error(denial()) to ToolStatus.DENIED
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

    private fun denial(): String = if (mode == RunMode.INTERACTIVE) {
        "The user declined this action. Don't retry it; ask what they would like instead."
    } else {
        "Not run: nobody is present to approve actions in this run. Describe what you would do instead."
    }
}
