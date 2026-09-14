package dev.pocketagent.flavor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.pocketagent.PocketAgentApp
import dev.pocketagent.free.Backend
import dev.pocketagent.free.BackendAdvisor
import dev.pocketagent.free.BackendPolicy
import dev.pocketagent.free.Budget
import dev.pocketagent.free.CatalogModel
import dev.pocketagent.free.DeviceProfiles
import dev.pocketagent.free.DownloadStatus
import dev.pocketagent.free.FreeModelProvider
import dev.pocketagent.free.ModelCatalog
import dev.pocketagent.free.Preferences
import dev.pocketagent.free.PrivacyPreference
import dev.pocketagent.free.Priority
import dev.pocketagent.free.Recommendation
import dev.pocketagent.free.ServerKind
import kotlinx.coroutines.launch

/**
 * The model part of Settings for the `free` flavor: the user states what matters to them, gets ranked
 * recommendations from every free model the app supports, picks one, and sets it up (download, server or key).
 */
@Composable
fun ModelSettingsSection(app: PocketAgentApp) {
    val provider = app.factory.provider as FreeModelProvider
    val settings = provider.settings
    val context = LocalContext.current
    var prefs by remember { mutableStateOf(settings.preferences) }
    var backend by remember { mutableStateOf(settings.backend) }
    var modelKey by remember { mutableStateOf(settings.modelKey) }
    var showAll by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val downloads by provider.downloads.collectAsState()
    val device = remember(refresh, downloads.values.count { !it.running }) { DeviceProfiles.current(context, provider.modelDir) }
    val ranked = remember(prefs, device) { BackendAdvisor.rank(prefs, device) }
    val eligible = ranked.filter { it.eligible }
    val problem = remember(backend, modelKey, downloads, refresh) { provider.setupProblem() }
    val current = modelKey?.let(ModelCatalog::byKey)

    fun updatePrefs(next: Preferences) {
        prefs = next
        settings.preferences = next
    }

    fun choose(rec: Recommendation) {
        settings.backend = rec.backend
        settings.modelKey = rec.model.key
        if (rec.backend == Backend.OWN_SERVER) settings.serverModel = rec.model.ollamaTag ?: rec.model.displayName
        backend = rec.backend
        modelKey = rec.model.key
        app.factory.reset()
        refresh++
    }

    SectionTitle("Model")
    Text(
        when (backend) {
            null -> "No model chosen yet. Say what matters to you below, then pick one of the recommendations."
            Backend.OWN_SERVER -> "Using ${settings.serverModel.ifBlank { "a model" }} on your own server."
            else -> "Using ${current?.displayName ?: "an unknown model"} (${backend?.label})."
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

    SectionTitle("What matters to you")
    ChoiceChips("Privacy", PrivacyPreference.entries, prefs.privacy, { it.label }) { updatePrefs(prefs.copy(privacy = it)) }
    ChoiceChips("Cost", Budget.entries, prefs.budget, { it.label }) { updatePrefs(prefs.copy(budget = it)) }
    ChoiceChips("Priority", Priority.entries, prefs.priority, { it.label }) { updatePrefs(prefs.copy(priority = it)) }
    ToggleRow("Must work offline", prefs.needsOffline) { updatePrefs(prefs.copy(needsOffline = it)) }
    ToggleRow("I run my own model server", prefs.hasOwnServer) { updatePrefs(prefs.copy(hasOwnServer = it)) }
    if (prefs.hasOwnServer) {
        var memoryText by remember { mutableStateOf(prefs.serverMemoryGb?.toString().orEmpty()) }
        OutlinedTextField(
            value = memoryText,
            onValueChange = { value ->
                memoryText = value.filter(Char::isDigit).take(5)
                updatePrefs(prefs.copy(serverMemoryGb = memoryText.toIntOrNull()))
            },
            label = { Text("Server memory in GB (optional)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    ToggleRow("Only OSI-approved licenses (Apache-2.0, MIT)", prefs.osiLicensesOnly) { updatePrefs(prefs.copy(osiLicensesOnly = it)) }
    Text("This phone: ${device.totalRamGb} GB RAM, ${device.freeStorageGb} GB free storage.", style = MaterialTheme.typography.bodySmall)

    SectionTitle("Recommended for you")
    if (eligible.isEmpty()) {
        Text("Nothing fits all of these preferences. Relax one of them to see options.", style = MaterialTheme.typography.bodyMedium)
    }
    val shown = if (showAll) ranked else eligible.take(3)
    shown.forEach { rec ->
        RecommendationCard(
            rec = rec,
            best = rec === eligible.firstOrNull(),
            selected = rec.backend == backend && rec.model.key == modelKey,
            onChoose = { choose(rec) },
        )
    }
    TextButton(onClick = { showAll = !showAll }) {
        Text(if (showAll) "Show only recommendations" else "Show all ${ranked.size} options, including ones that don't fit")
    }

    backend?.let { chosen ->
        SectionTitle("Set up")
        when (chosen) {
            Backend.ON_DEVICE -> current?.let { model -> OnDeviceSetup(provider, model, downloads[model.key]) { refresh++ } }
            Backend.OWN_SERVER -> ServerSetup(app, provider, current)
            Backend.GEMINI_FREE -> {
                KeySetup(app, FreeModelProvider.GEMINI_KEY, "Gemini API key", "Create a key at aistudio.google.com.") { refresh++ }
                val blocked = BackendPolicy.blockedToolGroups(chosen).joinToString { it.label.lowercase() }
                Text(
                    "Google's terms ask apps not to send personal information to the free tier, so these capabilities are off with this model: $blocked.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Backend.DEEPSEEK -> KeySetup(app, FreeModelProvider.DEEPSEEK_KEY, "DeepSeek API key", "Create a key and add credit at platform.deepseek.com.") { refresh++ }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
}

@Composable
private fun <T> ChoiceChips(title: String, options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Text(title, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { option ->
            FilterChip(selected = option == selected, onClick = { onSelect(option) }, label = { Text(label(option)) })
        }
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun RecommendationCard(rec: Recommendation, best: Boolean, selected: Boolean, onChoose: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (best) Text("Best match", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text("${rec.model.displayName} · ${rec.backend.label}", style = MaterialTheme.typography.titleSmall)
            Text("${rec.model.params} · ${rec.model.licenseName} · ${rec.model.maker}", style = MaterialTheme.typography.bodySmall)
            rec.reasons.forEach { Text((if (rec.eligible) "✓ " else "✗ ") + it, style = MaterialTheme.typography.bodySmall) }
            if (rec.eligible) {
                rec.caveats.forEach {
                    Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(rec.model.benchmarkNote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            when {
                selected -> Text("In use", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                rec.eligible -> TextButton(onClick = onChoose) { Text("Use this") }
            }
        }
    }
}

@Composable
private fun OnDeviceSetup(provider: FreeModelProvider, model: CatalogModel, status: DownloadStatus?, onChanged: () -> Unit) {
    val gguf = model.phoneGguf ?: return
    val file = gguf.toModelFile()
    val installed = remember(status) { provider.downloader.installedFile(file) != null }
    val sizeGb = "%.1f".format(file.sizeBytes / 1_000_000_000.0)
    when {
        installed -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${model.displayName} is downloaded ($sizeGb GB).", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = {
                provider.deleteModel(model)
                onChanged()
            }) { Text("Delete") }
        }
        status?.running == true -> Column {
            LinearProgressIndicator(
                progress = { if (status.totalBytes > 0) status.downloadedBytes.toFloat() / status.totalBytes else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("%.1f of %s GB".format(status.downloadedBytes / 1_000_000_000.0, sizeGb), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { provider.cancelDownload(model.key) }) { Text("Pause") }
            }
        }
        else -> Column {
            status?.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = { provider.startDownload(model) }) {
                Text(if ((status?.downloadedBytes ?: 0L) > 0L) "Resume download" else "Download $sizeGb GB")
            }
        }
    }
    Text(
        "Downloads from huggingface.co (${gguf.repo}) and is checked against its published SHA-256 before use. Use Wi-Fi; keep the app open until it finishes.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun ServerSetup(app: PocketAgentApp, provider: FreeModelProvider, suggested: CatalogModel?) {
    val settings = provider.settings
    val scope = rememberCoroutineScope()
    var kind by remember { mutableStateOf(settings.serverKind) }
    var url by remember { mutableStateOf(settings.serverBaseUrl) }
    var model by remember { mutableStateOf(settings.serverModel) }
    var testResult by remember { mutableStateOf<String?>(null) }

    ChoiceChips("Server software", ServerKind.entries, kind, { it.label }) {
        kind = it
        settings.serverKind = it
        app.factory.reset()
    }
    OutlinedTextField(
        value = url,
        onValueChange = {
            url = it.trim()
            settings.serverBaseUrl = url
            app.factory.reset()
        },
        label = { Text("Server address") },
        placeholder = { Text(kind.exampleUrl) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = model,
        onValueChange = {
            model = it.trim()
            settings.serverModel = model
            app.factory.reset()
        },
        label = { Text("Model name on the server") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    suggested?.let { Text(it.serverSetupHint, style = MaterialTheme.typography.bodySmall) }
    if (kind == ServerKind.OLLAMA) {
        Text(
            "Start Ollama with OLLAMA_CONTEXT_LENGTH=32768 (or more) so the agent's instructions aren't cut off, and OLLAMA_HOST=0.0.0.0 so the phone can reach it.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    KeySetup(app, FreeModelProvider.SERVER_KEY, "Server API key (only if your server needs one)", null) {}
    OutlinedButton(onClick = {
        testResult = "Testing…"
        scope.launch { testResult = provider.testServer() }
    }) { Text("Test connection") }
    testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Text("Tip: install Tailscale on the phone and the server, then use the server's 100.x.y.z address.", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun KeySetup(app: PocketAgentApp, name: String, label: String, help: String?, onChanged: () -> Unit) {
    var saved by remember(name) { mutableStateOf(app.secrets.secret(name) != null) }
    var input by remember(name) { mutableStateOf("") }
    if (saved) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$label saved, encrypted by the phone's Keystore.", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = {
                app.secrets.removeSecret(name)
                app.factory.reset()
                saved = false
                onChanged()
            }) { Text("Remove") }
        }
    } else {
        OutlinedTextField(
            value = input,
            onValueChange = { input = it },
            label = { Text(label) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(enabled = input.isNotBlank(), onClick = {
            app.secrets.putSecret(name, input)
            app.factory.reset()
            input = ""
            saved = true
            onChanged()
        }) { Text("Save key") }
    }
    help?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
