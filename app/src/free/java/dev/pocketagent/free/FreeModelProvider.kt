package dev.pocketagent.free

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import com.fasterxml.jackson.databind.ObjectMapper
import dev.pocketagent.PocketAgentApp
import dev.pocketagent.agent.AgentSession
import dev.pocketagent.agent.AgentTool
import dev.pocketagent.agent.Approver
import dev.pocketagent.agent.ModelProvider
import dev.pocketagent.agent.RunMode
import dev.pocketagent.agent.ToolGroup
import dev.pocketagent.llama.LlamaEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

data class DownloadStatus(val downloadedBytes: Long, val totalBytes: Long, val running: Boolean, val error: String? = null)

object DeviceProfiles {
    fun current(context: Context, modelDir: File): DeviceProfile {
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        modelDir.mkdirs()
        val freeBytes = StatFs(modelDir.path).availableBytes
        return DeviceProfile(
            totalRamGb = Math.round(memory.totalMem / 1_000_000_000.0).toInt(),
            freeStorageGb = (freeBytes / 1_000_000_000L).toInt(),
        )
    }
}

/** The free flavor's [ModelProvider]: on-device llama.cpp, the user's own server, the Gemini API or DeepSeek. */
class FreeModelProvider(private val app: PocketAgentApp) : ModelProvider {
    val settings = FreeSettings(app)

    /** Models live in credential-encrypted app storage, not shared storage. */
    val modelDir = File(app.filesDir, "models")

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // Slow local servers and long reasoning can take minutes before the first streamed byte.
        .readTimeout(10, TimeUnit.MINUTES)
        .build()

    val downloader = ModelDownloader(http, modelDir)
    val downloads = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()

    /** Model keys whose files are being removed; no download may start for them until that is done. Guarded by [jobs]. */
    private val removing = HashMap<String, Int>()
    private var wiping = false
    private var engine: Pair<String, LlamaEngine>? = null

    fun selectedModel(): CatalogModel? = settings.modelKey?.let(ModelCatalog::byKey)

    override fun setupProblem(): String? {
        val model = selectedModel()
        return when (settings.backend) {
            null -> "Choose a model in Settings first."
            Backend.ON_DEVICE -> when {
                model?.phoneGguf == null -> "Choose an on-device model in Settings."
                downloader.installedFile(model.phoneGguf.toModelFile()) == null -> "Download ${model.displayName} in Settings first."
                else -> null
            }
            Backend.OWN_SERVER -> when {
                settings.serverBaseUrl.isBlank() -> "Enter your server's address in Settings."
                settings.serverModel.isBlank() -> "Enter the model name on your server in Settings."
                else -> null
            }
            Backend.GEMINI_FREE -> when {
                model?.geminiModelId == null -> "Choose a Gemini API model in Settings."
                app.secrets.secret(GEMINI_KEY) == null -> "Add your Gemini API key in Settings."
                else -> null
            }
            Backend.DEEPSEEK -> when {
                model?.deepSeekModelId == null -> "Choose a DeepSeek model in Settings."
                app.secrets.secret(DEEPSEEK_KEY) == null -> "Add your DeepSeek API key in Settings."
                else -> null
            }
        }
    }

    override fun blockedToolGroups(): Set<ToolGroup> = settings.backend?.let(BackendPolicy::blockedToolGroups) ?: emptySet()

    /**
     * fetch_url runs without asking, so only a watched chat gets it. In an automation or sub-agent, text the run reads
     * (an SMS, a notification) could ask it to fetch a URL that carries private data away. The Claude flavor limits
     * those runs to a few searches for the same reason; this flavor has no search tool, so they have no web access.
     */
    override fun extraTools(mode: RunMode): List<AgentTool> =
        if (mode == RunMode.INTERACTIVE) listOf(FetchUrlTool(http)) else emptyList()

    override fun newSession(mode: RunMode, systemPrompt: String, tools: List<AgentTool>, isEnabled: (ToolGroup) -> Boolean, approver: Approver?): AgentSession {
        setupProblem()?.let { throw IllegalStateException(it) }
        val backendKind = settings.backend!!
        val backend: ChatBackend = when (backendKind) {
            Backend.ON_DEVICE -> {
                val model = selectedModel()!!
                // The model loads lazily on the generation thread, never on the caller's (possibly main) thread.
                LlamaChatBackend({ loadEngine(model) }, model)
            }
            Backend.OWN_SERVER -> HttpChatBackend(http, serverEndpoint())
            Backend.GEMINI_FREE -> HttpChatBackend(http, OpenAiEndpoint.gemini(app.secrets.secret(GEMINI_KEY)!!, selectedModel()!!.geminiModelId!!))
            Backend.DEEPSEEK -> HttpChatBackend(http, OpenAiEndpoint.deepSeek(app.secrets.secret(DEEPSEEK_KEY)!!, selectedModel()!!.deepSeekModelId!!))
        }
        val maxTokens = if (backendKind == Backend.ON_DEVICE) ON_DEVICE_MAX_TOKENS else 8192
        return ChatAgentLoop(backend, systemPrompt, tools, mode, approver, maxTokens, isEnabled)
    }

    private fun serverEndpoint(): OpenAiEndpoint = when (settings.serverKind) {
        ServerKind.OLLAMA -> OpenAiEndpoint.ollama(settings.serverBaseUrl, settings.serverModel)
        ServerKind.OPENAI_COMPATIBLE -> OpenAiEndpoint.server(settings.serverBaseUrl, settings.serverModel, app.secrets.secret(SERVER_KEY))
    }

    @Synchronized
    private fun loadEngine(model: CatalogModel): LlamaEngine {
        engine?.let { (key, loaded) ->
            if (key == model.key) return loaded
            loaded.close()
        }
        engine = null
        val file = downloader.installedFile(model.phoneGguf!!.toModelFile())
            ?: throw IllegalStateException("${model.displayName} isn't downloaded.")
        val loaded = LlamaEngine.load(app, file.path, LlamaEngine.LoadOptions(contextTokens = CONTEXT_TOKENS))
        engine = model.key to loaded
        return loaded
    }

    override fun describeError(e: Exception): String = when {
        e is BackendHttpException && (e.statusCode == 401 || e.statusCode == 403) -> "The API key was rejected. Check it in Settings."
        e is BackendHttpException && e.statusCode == 429 -> "Rate limited. Wait a moment and try again."
        e is BackendHttpException -> "The model server returned an error (HTTP ${e.statusCode}). ${e.body?.take(200).orEmpty()}"
        e is ConnectException || e is UnknownHostException || e is SocketTimeoutException -> when (settings.backend) {
            Backend.OWN_SERVER -> "Can't reach your server at ${settings.serverBaseUrl}. Check that it's running and that Tailscale is connected on both devices."
            else -> "Network error: ${e.message}. Check that Pocket Agent has the Network permission."
        }
        e is IOException -> "Network error: ${e.message}"
        else -> "Error: ${e.message ?: e.javaClass.simpleName}"
    }

    /** Checks the server's `/models` list; returns a sentence for the Settings screen. */
    suspend fun testServer(): String = withContext(Dispatchers.IO) {
        val base = settings.serverBaseUrl.trimEnd('/')
        if (base.isBlank()) return@withContext "Enter the server address first."
        val request = runCatching {
            Request.Builder().url("$base/models")
                .apply { app.secrets.secret(SERVER_KEY)?.let { header("Authorization", "Bearer $it") } }
                .build()
        }.getOrElse { return@withContext "That address isn't a valid URL." }
        runCatching {
            http.newBuilder().callTimeout(10, TimeUnit.SECONDS).build().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use "The server answered HTTP ${response.code}."
                val ids = ObjectMapper().readTree(response.body?.string().orEmpty()).path("data")
                    .mapNotNull { it.path("id").asText().takeIf(String::isNotBlank) }
                when {
                    ids.isEmpty() -> "Connected, but the server lists no models."
                    settings.serverModel in ids -> "Connected. ${settings.serverModel} is available."
                    else -> "Connected, but ${settings.serverModel.ifBlank { "that model" }} isn't listed. Available: ${ids.take(8).joinToString()}"
                }
            }
        }.getOrElse { "Couldn't connect: ${it.message}" }
    }

    fun startDownload(model: CatalogModel) {
        val file = model.phoneGguf?.toModelFile() ?: return
        synchronized(jobs) {
            if (wiping || model.key in removing) return
            val previous = jobs[model.key]
            if (previous?.isActive == true) return
            jobs[model.key] = scope.launch {
                // A paused download may still be letting go of the .part file; two writers must never share it. The
                // wait can't be cancelled: deleteModel and wipe wait for this job alone, and that has to mean every
                // earlier download for the model has stopped too.
                withContext(NonCancellable) { previous?.join() }
                ensureActive()
                setStatus(model.key, DownloadStatus(0, file.sizeBytes, running = true))
                try {
                    downloader.download(file) { progress ->
                        setStatus(model.key, DownloadStatus(progress.downloadedBytes, progress.totalBytes, running = true))
                    }
                    setStatus(model.key, DownloadStatus(file.sizeBytes, file.sizeBytes, running = false))
                } catch (c: CancellationException) {
                    downloads.update { it + (model.key to (it[model.key]?.copy(running = false) ?: DownloadStatus(0, file.sizeBytes, false))) }
                    throw c
                } catch (e: Exception) {
                    setStatus(model.key, DownloadStatus(0, file.sizeBytes, running = false, error = e.message ?: "Download failed."))
                }
            }
        }
    }

    fun cancelDownload(key: String) = synchronized(jobs) { jobs[key]?.cancel() }

    fun deleteModel(model: CatalogModel) {
        val file = model.phoneGguf?.toModelFile() ?: return
        val unfinished = synchronized(jobs) {
            jobs[model.key]?.takeUnless { it.isCompleted }?.also {
                it.cancel()
                removing[model.key] = (removing[model.key] ?: 0) + 1
            }
        }
        synchronized(this) {
            if (engine?.first == model.key) {
                engine?.second?.close()
                engine = null
            }
        }
        downloader.delete(file)
        downloads.update { it - model.key }
        // A download that was still winding down can write its .part file or its status once more after the lines
        // above. Clear both again when it has really stopped, and only then allow a new download.
        if (unfinished != null) {
            scope.launch {
                try {
                    unfinished.join()
                    downloader.delete(file)
                    downloads.update { it - model.key }
                } finally {
                    synchronized(jobs) { removing[model.key]?.let { n -> if (n <= 1) removing.remove(model.key) else removing[model.key] = n - 1 } }
                }
            }
        }
    }

    private fun setStatus(key: String, status: DownloadStatus) = downloads.update { it + (key to status) }

    override fun reset() {
        synchronized(this) {
            engine?.second?.close()
            engine = null
        }
    }

    override fun wipe() {
        reset()
        val unfinished = synchronized(jobs) {
            jobs.values.filterNot { it.isCompleted }.onEach { it.cancel() }.also { if (it.isNotEmpty()) wiping = true }
        }
        modelDir.deleteRecursively()
        downloads.value = emptyMap()
        // As in deleteModel: sweep once more when the cancelled downloads have really stopped.
        if (unfinished.isNotEmpty()) {
            scope.launch {
                try {
                    unfinished.joinAll()
                    modelDir.deleteRecursively()
                    downloads.value = emptyMap()
                } finally {
                    synchronized(jobs) { wiping = false }
                }
            }
        }
        settings.clear()
        listOf(GEMINI_KEY, DEEPSEEK_KEY, SERVER_KEY).forEach(app.secrets::removeSecret)
    }

    companion object {
        const val GEMINI_KEY = "gemini_api_key"
        const val DEEPSEEK_KEY = "deepseek_api_key"
        const val SERVER_KEY = "server_api_key"

        /** Enough for the system prompt, tool schemas and a few tool round trips on a phone. */
        private const val CONTEXT_TOKENS = 12_288
        private const val ON_DEVICE_MAX_TOKENS = 2048
    }
}
