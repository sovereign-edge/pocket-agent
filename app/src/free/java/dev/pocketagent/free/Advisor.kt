package dev.pocketagent.free

import dev.pocketagent.agent.ToolGroup

/** Where the free flavor's model runs. */
enum class Backend(val label: String) {
    ON_DEVICE("On this phone"),
    OWN_SERVER("Your own server"),
    GEMINI_FREE("Gemini API (free)"),
    DEEPSEEK("DeepSeek API (paid, low cost)"),
}

enum class PrivacyPreference(val label: String) {
    /** Nothing the agent reads may leave the phone. */
    PHONE_ONLY("Nothing leaves my phone"),

    /** A computer the user controls (over Tailscale or LAN) is acceptable. */
    MY_DEVICES("Only my own devices"),

    /** A cloud model provider may process prompts. */
    PROVIDER_OK("A cloud provider is fine"),
}

enum class Budget(val label: String) { FREE("Free only"), CHEAP("A few dollars a month is fine") }

enum class Priority(val label: String) { SPEED("Fast replies"), BALANCED("Balanced"), QUALITY("Best answers") }

data class Preferences(
    val privacy: PrivacyPreference,
    val budget: Budget,
    val needsOffline: Boolean,
    val priority: Priority,
    val hasOwnServer: Boolean,
    /** Unified memory / VRAM of the user's server in GB, if they have one and know it. */
    val serverMemoryGb: Int? = null,
    /** Only models under OSI-approved licenses (Apache-2.0, MIT). */
    val osiLicensesOnly: Boolean = false,
)

data class DeviceProfile(val totalRamGb: Int, val freeStorageGb: Int)

data class Recommendation(
    val backend: Backend,
    val model: CatalogModel,
    val eligible: Boolean,
    val score: Int,
    /** Why it fits, or, when not eligible, why not. */
    val reasons: List<String>,
    val caveats: List<String>,
)

/** Rules that follow from each backend's terms, independent of the user's preferences. */
object BackendPolicy {
    /**
     * Tool groups a backend may not use. The Gemini API's terms ask developers not to send personal or sensitive
     * information to its unpaid tier (which may be used for training and read by reviewers), so tools that read
     * messages, notifications, the screen, files or the user's memory are switched off for it.
     */
    fun blockedToolGroups(backend: Backend): Set<ToolGroup> = when (backend) {
        Backend.GEMINI_FREE -> setOf(ToolGroup.PERSONAL, ToolGroup.SCREEN, ToolGroup.FILES, ToolGroup.MEMORY)
        else -> emptySet()
    }
}

/**
 * Ranks every (backend, model) combination the catalog allows against the user's preferences, so Settings can lead
 * with a recommendation while still listing everything. Hard constraints (offline, privacy, budget, license, having a
 * server, memory and storage) make an option ineligible; the speed/quality preference only changes the order.
 */
object BackendAdvisor {

    /** Server memory assumed for filtering when the user has a server but didn't say how big. */
    private const val UNKNOWN_SERVER_MEMORY_GB = 32

    fun rank(prefs: Preferences, device: DeviceProfile, catalog: List<CatalogModel> = ModelCatalog.all): List<Recommendation> =
        candidates(catalog)
            .map { (backend, model) -> evaluate(backend, model, prefs, device) }
            .sortedWith(compareByDescending<Recommendation> { it.eligible }.thenByDescending { it.score })

    /** The top eligible option, or null if the preferences rule everything out. */
    fun best(prefs: Preferences, device: DeviceProfile, catalog: List<CatalogModel> = ModelCatalog.all): Recommendation? =
        rank(prefs, device, catalog).firstOrNull { it.eligible }

    private fun candidates(catalog: List<CatalogModel>): List<Pair<Backend, CatalogModel>> = buildList {
        for (model in catalog) {
            if (model.phoneGguf != null && model.phoneRamGb != null) add(Backend.ON_DEVICE to model)
            add(Backend.OWN_SERVER to model)
            if (model.geminiModelId != null) add(Backend.GEMINI_FREE to model)
            if (model.deepSeekModelId != null) add(Backend.DEEPSEEK to model)
        }
    }

    private fun evaluate(backend: Backend, model: CatalogModel, prefs: Preferences, device: DeviceProfile): Recommendation {
        val blockers = mutableListOf<String>()
        val reasons = mutableListOf<String>()
        val caveats = mutableListOf<String>()

        val leavesPhone = backend != Backend.ON_DEVICE
        val cloud = backend == Backend.GEMINI_FREE || backend == Backend.DEEPSEEK
        if (prefs.needsOffline && leavesPhone) blockers += "Needs an internet connection."
        if (prefs.privacy == PrivacyPreference.PHONE_ONLY && leavesPhone) blockers += "Sends what the agent reads off the phone."
        if (prefs.privacy == PrivacyPreference.MY_DEVICES && cloud) blockers += "Sends what the agent reads to a cloud provider."
        if (prefs.budget == Budget.FREE && backend == Backend.DEEPSEEK) blockers += "Costs money per use."
        if (prefs.osiLicensesOnly && !model.license.osiApproved) blockers += "${model.licenseName} is not an OSI-approved license."

        when (backend) {
            Backend.ON_DEVICE -> {
                val ram = model.phoneRamGb!!
                val download = model.phoneDownloadGb!!
                if (device.totalRamGb < ram) blockers += "Needs about $ram GB of phone RAM; this phone has ${device.totalRamGb} GB."
                if (device.freeStorageGb < download + 1) blockers += "Needs about ${"%.1f".format(download + 1)} GB free storage; ${device.freeStorageGb} GB available."
                reasons += "Runs entirely on the phone: private and works offline."
                reasons += "One-time ${"%.1f".format(download)} GB download from Hugging Face."
                caveats += "Phone-sized models handle simple, single-step tasks well but get lost in long multi-step ones."
                if (model.speedScore < 40) caveats += "Slow on a phone: expect a noticeable wait before the first word on long requests."
            }
            Backend.OWN_SERVER -> {
                val available = prefs.serverMemoryGb ?: UNKNOWN_SERVER_MEMORY_GB
                if (!prefs.hasOwnServer) {
                    blockers += "Needs a computer you control running Ollama, LM Studio or llama.cpp."
                } else if (model.serverMemoryGb > available) {
                    blockers += "Needs about ${model.serverMemoryGb} GB of server memory" +
                        (prefs.serverMemoryGb?.let { "; yours has $it GB." } ?: ".")
                }
                reasons += "Data only goes to a machine you control."
                reasons += model.serverSetupHint
                if (prefs.serverMemoryGb == null && prefs.hasOwnServer) caveats += "Tell us the server's memory for an exact fit; assuming $UNKNOWN_SERVER_MEMORY_GB GB."
                caveats += "The server must be on and reachable (Tailscale works well) whenever the agent runs, including automations."
                if (model.ollamaTag != null) caveats += "Ollama defaults to a short context window that cuts off the agent's instructions; start it with OLLAMA_CONTEXT_LENGTH=32768 or higher."
                if (model.sizeClass == SizeClass.PHONE) caveats += "This model is phone-sized, so a server mainly saves battery rather than adding quality."
            }
            Backend.GEMINI_FREE -> {
                reasons += "Free, fast, and much stronger than phone-sized models."
                caveats += "Google's terms ask apps not to send personal information to the free tier, which may be used for training and read by human reviewers. So with this backend the agent can't read your SMS, notifications, screen, files or memory; it works as a general assistant only."
                caveats += "Free-tier rate limits apply, and Google can change or end the free tier."
            }
            Backend.DEEPSEEK -> {
                reasons += "Close to Claude on tool use for a few cents a day of typical use."
                caveats += "Prompts, including SMS, notifications and screen text the agent reads, are stored on DeepSeek's servers in China and may be used for training unless you opt out by email."
            }
        }
        model.note?.let { reasons += it }
        if (!model.license.osiApproved) caveats += "${model.licenseName}: free to use, but with conditions on large commercial use."

        val speedWeight = when (prefs.priority) {
            Priority.SPEED -> 0.6
            Priority.BALANCED -> 0.35
            Priority.QUALITY -> 0.15
        }
        // Hosted APIs run big models on datacenter hardware, so they feel fast regardless of model size.
        val speed = if (cloud) maxOf(model.speedScore, 80) else model.speedScore
        val privacyBonus = when (backend) {
            Backend.ON_DEVICE -> 12
            Backend.OWN_SERVER -> 8
            else -> 0
        }
        // A backend that can't use the phone's personal tools is worth less for a phone agent.
        val toolPenalty = if (BackendPolicy.blockedToolGroups(backend).isNotEmpty()) 15 else 0
        val score = (model.toolScore * (1 - speedWeight) + speed * speedWeight).toInt() + privacyBonus - toolPenalty

        return Recommendation(
            backend = backend,
            model = model,
            eligible = blockers.isEmpty(),
            score = score,
            reasons = if (blockers.isEmpty()) reasons else blockers,
            caveats = caveats,
        )
    }
}
