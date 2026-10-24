package com.zoffl.mybot.ui.settings.providers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.ModelPicker

@Composable
internal fun ProvidersScreen(
    catalog: ProviderCatalog,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    login: (String, String) -> Unit,
    setDefault: (ModelRef) -> Unit,
    auth: ProviderAuthState,
    respond: (String, String) -> Unit,
    cancelAuth: () -> Unit,
    enabled: Boolean = true,
) {
    var providersOpen by remember { mutableStateOf(false) }
    var modelsOpen by remember { mutableStateOf(false) }
    var selectedProvider by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    SettingsCategory("Providers") {
        if (loading && !auth.running) SettingsRow("Loading provider settings...")
        val authenticated = catalog.providers.filter { it.authenticated }
        if (authenticated.isEmpty() && !loading) SettingsRow("No authenticated providers")
        authenticated.forEach { SettingsRow(it.name, "Authenticated") }
        SettingsRow("Authenticate provider", enabled = enabled && !loading) { providersOpen = true }
    }
    SettingsCategory("Default model") {
        SettingsRow("Choose default model",
            catalog.defaultModel?.let { ref -> "${catalog.models.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${ref.provider}" } ?: "Choose a default model.",
            enabled = enabled && !loading && catalog.models.isNotEmpty()) { modelsOpen = true }
    }
    error?.let {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(it, modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry, enabled = enabled && !loading) { Text("Retry") }
        }
    }
    if (providersOpen) AlertDialog(
        onDismissRequest = { providersOpen = false },
        title = { Text("Authenticate provider") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(search, { search = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Search providers") }, leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    shape = RoundedCornerShape(16.dp), singleLine = true)
                val filtered = catalog.providers.filter { it.name.contains(search, true) || it.id.contains(search, true) }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(filtered, key = { it.id }) { provider ->
                        DialogChoice(provider.name) { selectedProvider = provider.id; providersOpen = false }
                    }
                    if (filtered.isEmpty()) item {
                        Text("No providers found.", modifier = Modifier.padding(vertical = 16.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { providersOpen = false }) { Text("Cancel") } },
    )
    selectedProvider?.let { id -> catalog.providers.firstOrNull { it.id == id }?.let { provider ->
        AlertDialog(
            onDismissRequest = { selectedProvider = null },
            title = { Text(provider.name) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (provider.methods.isEmpty()) Text("This provider uses credentials supplied by its environment.",
                        style = MaterialTheme.typography.bodyMedium)
                    provider.methods.forEach { method -> DialogChoice(method.name) {
                        selectedProvider = null
                        login(provider.id, method.id)
                    } }
                }
            },
            confirmButton = { TextButton(onClick = { selectedProvider = null }) { Text("Cancel") } },
        )
    } }
    if (modelsOpen) ModelPicker(catalog.models, catalog.defaultModel, onSelect = { ref -> modelsOpen = false; setDefault(ref) }, onDismiss = { modelsOpen = false })
    if (auth.running) AuthDialog(auth, respond, cancelAuth)
}

@Composable
private fun AuthDialog(auth: ProviderAuthState, respond: (String, String) -> Unit, cancel: () -> Unit) {
    var value by remember(auth.prompt?.id) { mutableStateOf("") }
    var linkError by remember { mutableStateOf<String?>(null) }
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text("Authenticate provider") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                auth.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                auth.url?.let { url ->
                    Text(url, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = {
                        try { uri.openUri(url) } catch (_: Exception) { linkError = "Could not open the browser." }
                    }) { Text("Open browser") }
                }
                linkError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                auth.prompt?.let { prompt ->
                    Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
                    if (prompt.type == "select") prompt.options.forEach { option ->
                        DialogChoice(option.label) { respond(prompt.id, option.id) }
                    } else OutlinedTextField(
                        value, { value = it },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        label = { Text(if (prompt.type == "secret") "API key" else "Response") },
                        placeholder = { Text(prompt.placeholder.orEmpty()) },
                        visualTransformation = if (prompt.type == "secret") PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = if (prompt.type == "secret") KeyboardType.Password else KeyboardType.Text),
                        singleLine = true,
                    )
                } ?: Text("Waiting for authentication...", style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = { auth.prompt?.let { respond(it.id, value) } }, enabled = auth.prompt != null && auth.prompt.type != "select") { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
    )
}

@Composable
private fun DialogChoice(label: String, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp), color = Color.Transparent) {
        Text(label, modifier = Modifier.heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 16.dp),
            style = MaterialTheme.typography.bodyLarge)
    }
}
