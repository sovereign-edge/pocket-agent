package dev.pocketagent.free

import android.content.Context

enum class ServerKind(val label: String, val exampleUrl: String) {
    OLLAMA("Ollama", "http://100.x.y.z:11434/v1"),
    OPENAI_COMPATIBLE("LM Studio or llama.cpp", "http://100.x.y.z:1234/v1"),
}

/** The free flavor's model choice and preferences. Keys for hosted APIs live in SecretStore. */
class FreeSettings(context: Context) {
    private val prefs = context.getSharedPreferences("free_settings", Context.MODE_PRIVATE)

    var backend: Backend?
        get() = prefs.getString("backend", null)?.let { name -> Backend.entries.firstOrNull { it.name == name } }
        set(value) = prefs.edit().putString("backend", value?.name).apply()

    /** Catalog key of the chosen model (on-device and hosted APIs). */
    var modelKey: String?
        get() = prefs.getString("model_key", null)
        set(value) = prefs.edit().putString("model_key", value).apply()

    var serverKind: ServerKind
        get() = prefs.getString("server_kind", null)?.let { name -> ServerKind.entries.firstOrNull { it.name == name } } ?: ServerKind.OLLAMA
        set(value) = prefs.edit().putString("server_kind", value.name).apply()

    var serverBaseUrl: String
        get() = prefs.getString("server_base_url", "")!!
        set(value) = prefs.edit().putString("server_base_url", value.trim()).apply()

    /** Model name as the server knows it, e.g. an Ollama tag. */
    var serverModel: String
        get() = prefs.getString("server_model", "")!!
        set(value) = prefs.edit().putString("server_model", value.trim()).apply()

    var preferences: Preferences
        get() = Preferences(
            privacy = enumOr("pref_privacy", PrivacyPreference.PHONE_ONLY),
            budget = enumOr("pref_budget", Budget.FREE),
            needsOffline = prefs.getBoolean("pref_offline", false),
            priority = enumOr("pref_priority", Priority.BALANCED),
            hasOwnServer = prefs.getBoolean("pref_has_server", false),
            serverMemoryGb = prefs.getInt("pref_server_gb", 0).takeIf { it > 0 },
            osiLicensesOnly = prefs.getBoolean("pref_osi_only", false),
        )
        set(value) = prefs.edit()
            .putString("pref_privacy", value.privacy.name)
            .putString("pref_budget", value.budget.name)
            .putBoolean("pref_offline", value.needsOffline)
            .putString("pref_priority", value.priority.name)
            .putBoolean("pref_has_server", value.hasOwnServer)
            .putInt("pref_server_gb", value.serverMemoryGb ?: 0)
            .putBoolean("pref_osi_only", value.osiLicensesOnly)
            .apply()

    fun clear() = prefs.edit().clear().apply()

    private inline fun <reified E : Enum<E>> enumOr(key: String, default: E): E =
        prefs.getString(key, null)?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default
}
