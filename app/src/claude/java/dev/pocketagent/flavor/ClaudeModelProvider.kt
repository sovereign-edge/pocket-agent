package dev.pocketagent.flavor

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import dev.pocketagent.PocketAgentApp
import dev.pocketagent.Settings
import dev.pocketagent.agent.AgentLoop
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentTool
import dev.pocketagent.agent.Approver
import dev.pocketagent.agent.ModelProvider
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.ToolGroup

/** Build-flavor entry point: the `claude` flavor reaches Claude through the Anthropic API. */
object Flavor {
    const val NAME = "claude"

    const val DATA_FLOW_TEXT =
        "What leaves the phone: your messages to the agent, the tool results it reads (which can include SMS, " +
            "notifications, calendar entries and screenshots), your memory and skill index, and web searches, all sent " +
            "only to Anthropic's API over TLS, or in bridge mode to your own Claude Code session over your VPN. There is " +
            "no other server, analytics, or Google Play Services dependency. Everything else stays in this app's private storage."

    fun createProvider(app: PocketAgentApp): ModelProvider = ClaudeModelProvider(app)
}

class ClaudeModelProvider(private val app: PocketAgentApp) : ModelProvider {

    @Volatile
    private var cachedClient: Pair<String, AnthropicClient>? = null

    /** The only model client in this flavor, and it only talks to api.anthropic.com. */
    @Synchronized
    private fun client(): AnthropicClient? {
        val key = app.secrets.apiKey() ?: return null
        cachedClient?.let { (cachedKey, client) -> if (cachedKey == key) return client }
        return AnthropicOkHttpClient.builder().apiKey(key).maxRetries(3).build().also { cachedClient = key to it }
    }

    override fun setupProblem(): String? =
        if (app.secrets.hasApiKey()) null else "Add your Anthropic API key in Settings first, or use Claude Code through the bridge."

    /** These runs get a few searches and no fetch: see [AgentLoop.buildParams]. */
    override fun backgroundWebNote(): String = "on the web you can run a few searches but not open pages"

    override fun newSession(mode: RunMode, systemPrompt: String, tools: List<AgentTool>, isEnabled: (ToolGroup) -> Boolean, approver: Approver?): AgentSession {
        client() ?: throw IllegalStateException("No API key is configured.")
        val settings = app.settings
        return AgentLoop(
            // Looked up on every request: a key saved since the last turn takes effect without losing the chat.
            client = { client() ?: throw IllegalStateException("No API key is configured.") },
            model = settings.model,
            effort = if (mode == RunMode.SUBAGENT) "low" else Settings.effortFor(settings.model, settings.effort),
            systemPrompt = systemPrompt,
            tools = tools,
            mode = mode,
            approver = approver,
            isEnabled = isEnabled,
        )
    }

    override fun describeError(e: Exception): String = when (e) {
        is UnauthorizedException -> "The API key was rejected. Check it in Settings."
        is RateLimitException -> "Rate limited by the API. Wait a moment and try again."
        is AnthropicServiceException -> "API error ${e.statusCode()}: ${e.message}"
        is AnthropicIoException -> "Network error: ${e.message}. Check that Pocket Agent has the Network permission."
        else -> "Error: ${e.message ?: e.javaClass.simpleName}"
    }

    @Synchronized
    override fun reset() {
        cachedClient?.second?.close()
        cachedClient = null
    }
}
