package dev.pocketagent.flavor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.pocketagent.PocketAgentApp
import dev.pocketagent.Settings

/** The model part of Settings for the `claude` flavor: API key, model and effort. */
@Composable
fun ModelSettingsSection(app: PocketAgentApp) {
    val settings = app.settings
    var keyInput by remember { mutableStateOf("") }
    var hasKey by remember { mutableStateOf(app.secrets.hasApiKey()) }
    var model by remember { mutableStateOf(settings.model) }
    var effort by remember { mutableStateOf(settings.effort) }

    Text("Claude API (optional standalone mode)", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
    Text(
        "Lets Pocket Agent's own chat, memory and automations run without your computer. Billed per token through a Claude Console API key.",
        style = MaterialTheme.typography.bodySmall,
    )
    if (hasKey) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("API key saved, encrypted by the phone's Keystore.", Modifier.weight(1f))
            TextButton(onClick = {
                app.secrets.clearApiKey()
                app.factory.reset()
                hasKey = false
            }) { Text("Remove") }
        }
    } else {
        OutlinedTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            label = { Text("Anthropic API key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(enabled = keyInput.startsWith("sk-ant-"), onClick = {
            app.secrets.putApiKey(keyInput)
            app.factory.reset()
            keyInput = ""
            hasKey = true
        }) { Text("Save key") }
    }
    OutlinedTextField(
        value = model,
        onValueChange = {
            model = it
            settings.model = it
            // Don't leave a level selected that the new model would reject.
            val fitting = Settings.effortFor(it.trim(), effort)
            if (fitting != effort) {
                effort = fitting
                settings.effort = fitting
            }
        },
        label = { Text("Model") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Text("Effort (higher is more thorough, slower and costs more)", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Settings.effortsFor(model.trim()).forEach { level ->
            FilterChip(selected = effort == level, onClick = {
                effort = level
                settings.effort = level
            }, label = { Text(level) })
        }
    }
    Text("A new key applies right away, in a running chat too. Model and effort apply from the next new chat.", style = MaterialTheme.typography.bodySmall)
}
