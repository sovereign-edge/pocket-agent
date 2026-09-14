package dev.pocketagent.flavor

import dev.pocketagent.PocketAgentApp
import dev.pocketagent.agent.ModelProvider
import dev.pocketagent.free.FreeModelProvider

/** Build-flavor entry point: the `free` flavor runs open-weight models on the phone, your own server, or a hosted API. */
object Flavor {
    const val NAME = "free"

    const val DATA_FLOW_TEXT =
        "What leaves the phone depends on the model you choose. With an on-device model, nothing does: prompts, tool " +
            "results and replies stay on the phone. Your own server receives prompts and the tool results the agent reads " +
            "(which can include SMS, notifications and screen text) over your network. The Gemini API and DeepSeek receive " +
            "them under their own terms, shown when you pick them. Model files download from huggingface.co, and fetch_url " +
            "contacts the sites the agent reads. There are no analytics and no Google Play Services dependency."

    fun createProvider(app: PocketAgentApp): ModelProvider = FreeModelProvider(app)
}
