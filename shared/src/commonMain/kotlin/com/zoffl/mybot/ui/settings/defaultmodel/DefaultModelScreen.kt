package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.ModelPicker

private sealed interface ProviderDialog {
    data object Models : ProviderDialog
    data object AuthMethods : ProviderDialog
    data class Providers(val method: String) : ProviderDialog
    data class ProviderMethods(val provider: String) : ProviderDialog
    data class Authenticating(val provider: String, val returnTo: ProviderDialog?) : ProviderDialog
    data class Setup(val provider: String, val method: String, val returnTo: ProviderDialog?) : ProviderDialog
}

@Composable
internal fun DefaultModelScreen(
    catalog: ProviderCatalog,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    login: (String, String, () -> Unit) -> Unit,
    currentModel: ModelRef?,
    canSelectCurrent: Boolean,
    query: ((com.zoffl.mybot.settings.ProviderQuery) -> Unit)?,
    refresh: (() -> Unit)?,
    cancelRefresh: () -> Unit,
    selectModel: (ModelRef, Boolean, () -> Unit) -> Unit,
    auth: ProviderAuthState,
    respond: (String, String) -> Unit,
    cancelAuth: () -> Unit,
    enabled: Boolean = true,
) {
    var dialog by remember { mutableStateOf<ProviderDialog?>(null) }
    var search by remember { mutableStateOf("") }
    fun navigate(destination: ProviderDialog?) {
        search = ""
        if (dialog == ProviderDialog.Models && destination != ProviderDialog.Models) cancelRefresh()
        if (destination == null) query?.invoke(com.zoffl.mybot.settings.ProviderQuery())
        dialog = destination
    }
    fun startLogin(provider: String, method: String, returnTo: ProviderDialog?) {
        val option = catalog.providers.first { it.id == provider }.methods.first { it.id == method }
        if (!option.interactive) {
            dialog = ProviderDialog.Setup(provider, method, returnTo)
            return
        }
        dialog = ProviderDialog.Authenticating(provider, returnTo)
        login(provider, method) { navigate(null) }
    }
    LaunchedEffect(dialog, search) {
        val open = dialog
        if (open is ProviderDialog.Providers) query?.invoke(com.zoffl.mybot.settings.ProviderQuery(providerSearch = search, method = open.method))
    }
    val modelName: (ModelRef) -> String = { ref ->
        catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId
    }
    val providerName: (ModelRef) -> String = { ref ->
        catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider
    }
    if (currentModel != null) SettingsCategory("Current model") {
        SettingsRow(modelName(currentModel), providerName(currentModel))
    }
    catalog.defaultModel?.let { model ->
        SettingsCategory("Default model") { SettingsRow(modelName(model), providerName(model)) }
    }
    SettingsCategory("Providers") {
        if (loading && !auth.running) SettingsRow("Loading provider settings...")
        val configured = catalog.providers.filter { it.configured }
        if (configured.isEmpty() && !loading) SettingsRow("No configured providers")
        configured.forEach { provider ->
            SettingsRow(provider.name, provider.status.orEmpty(), enabled = enabled && !loading && provider.methods.isNotEmpty()) {
                val method = provider.methods.singleOrNull()
                if (method == null) navigate(ProviderDialog.ProviderMethods(provider.id))
                else startLogin(provider.id, method.id, null)
            }
        }
        SettingsRow("Add provider", "Use an account or API key", enabled = enabled && !loading) { navigate(ProviderDialog.AuthMethods) }
    }
    SettingsCategory("Models") {
        SettingsRow("Choose model", "Select for this conversation or set a default", enabled = enabled && !loading) {
            query?.invoke(com.zoffl.mybot.settings.ProviderQuery())
            refresh?.invoke()
            navigate(ProviderDialog.Models)
        }
    }
    (error ?: catalog.selectionError)?.let {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(it, modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry, enabled = enabled && !loading) { Text("Retry") }
        }
    }
    when (val open = dialog) {
        ProviderDialog.Models -> ModelPicker(catalog.models, currentModel, catalog.defaultModel, canSelectCurrent,
            enabled && !loading, error,
            onSelect = { ref, persist -> selectModel(ref, persist) { navigate(null) } },
            onSignIn = { navigate(ProviderDialog.AuthMethods) }, onDismiss = { navigate(null) },
            onQuery = { search, scope -> query?.invoke(com.zoffl.mybot.settings.ProviderQuery(modelSearch = search, scope = scope)) },
            scope = catalog.scope, hasScopes = catalog.hasScopes, refreshing = catalog.refreshing, refreshError = catalog.refreshError, diagnostics = catalog.diagnostics)
        ProviderDialog.AuthMethods -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Select authentication method:") },
            text = {
                Column {
                    if (catalog.providers.any { provider -> provider.methods.any { it.id == "oauth" } }) {
                        DialogChoice("Sign in with an account", enabled = enabled && !loading) { navigate(ProviderDialog.Providers("oauth")) }
                    }
                    if (catalog.providers.any { provider -> provider.methods.any { it.id == "api_key" } }) {
                        DialogChoice("Sign in with an API key", enabled = enabled && !loading) { navigate(ProviderDialog.Providers("api_key")) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
        )
        is ProviderDialog.Providers -> AlertDialog(
            onDismissRequest = { navigate(ProviderDialog.AuthMethods) },
            title = { Text("Select provider to configure:") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (open.method == "oauth") "Sign in with an account" else "Sign in with an API key",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(search, { search = it }, modifier = Modifier.fillMaxWidth(),
                        label = { Text("Search providers") }, leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        shape = RoundedCornerShape(16.dp), singleLine = true)
                    val filtered = catalog.providerMatches.distinct().mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
                        .filter { provider -> provider.methods.any { it.id == open.method } }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                        items(filtered, key = { it.id }) { provider ->
                            DialogChoice(provider.name, provider.methods.firstOrNull { it.id == open.method }?.status, enabled && !loading) {
                                startLogin(provider.id, open.method, open)
                            }
                        }
                        if (filtered.isEmpty()) item {
                            Text("No matching providers", modifier = Modifier.padding(vertical = 16.dp),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { navigate(ProviderDialog.AuthMethods) }) { Text("Cancel") } },
        )
        is ProviderDialog.ProviderMethods -> catalog.providers.firstOrNull { it.id == open.provider }?.let { provider ->
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text("Select authentication method for ${provider.name}:") },
                text = {
                    Column {
                        provider.methods.forEach { method ->
                            DialogChoice(method.name, method.status, enabled = enabled && !loading) {
                                startLogin(provider.id, method.id, open)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
            )
        }
        is ProviderDialog.Authenticating -> AuthDialog(auth, catalog.providers.first { it.id == open.provider }.name, respond) {
            cancelAuth()
            navigate(open.returnTo)
        }
        is ProviderDialog.Setup -> {
            val provider = catalog.providers.first { it.id == open.provider }
            val method = provider.methods.first { it.id == open.method }
            AlertDialog(
                onDismissRequest = { navigate(open.returnTo) },
                title = { Text("${provider.name} setup") },
                text = { Column { Text(method.name); Text(method.status) } },
                confirmButton = { TextButton(onClick = { navigate(open.returnTo) }) { Text("Close") } },
            )
        }
        null -> Unit
    }
}
@Composable
private fun AuthDialog(auth: ProviderAuthState, providerName: String, respond: (String, String) -> Unit, cancel: () -> Unit) {
    var value by remember(auth.prompt?.id) { mutableStateOf("") }
    var linkError by remember { mutableStateOf<String?>(null) }
    val uri = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var copyStatus by remember(auth.url, auth.userCode) { mutableStateOf<String?>(null) }
    val starting = auth.url == null && auth.userCode == null && auth.prompt == null
    LaunchedEffect(auth.url, auth.eventType) {
        if (auth.eventType == "auth_url") auth.url?.let { url ->
            try { uri.openUri(url) } catch (_: Exception) { linkError = "Could not open the browser." }
        }
    }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text("Login to $providerName") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!starting) auth.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                auth.userCode?.let { Text(it, style = MaterialTheme.typography.headlineSmall) }
                auth.url?.let { url ->
                    Text(url, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row {
                        TextButton(onClick = {
                            auth.userCode?.let { clipboard.setText(AnnotatedString(it)); copyStatus = "Code copied to clipboard" }
                            try { uri.openUri(url) } catch (_: Exception) { linkError = "Could not open the browser." }
                        }) { Text("Open browser") }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(url))
                            copyStatus = "URL copied to clipboard"
                        }) { Text("Copy URL") }
                    }
                }
                copyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                linkError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                auth.prompt?.let { prompt ->
                    Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
                    if (prompt.type == "select") prompt.options.forEach { option ->
                        DialogChoice(option.label) { respond(prompt.id, option.id) }
                    } else OutlinedTextField(
                        value, { value = it },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        label = { Text("Response") },
                        placeholder = { Text(prompt.placeholder.orEmpty()) },
                        visualTransformation = if (prompt.type == "secret") PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (prompt.type == "secret") KeyboardType.Password else KeyboardType.Text,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { respond(prompt.id, value) }),
                        singleLine = true,
                    )
                } ?: if (starting) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(auth.message ?: "Starting sign-in...", style = MaterialTheme.typography.bodyMedium)
                    }
                } else Text("Waiting for authentication...", style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = { auth.prompt?.let { respond(it.id, value) } }, enabled = auth.prompt != null && auth.prompt.type != "select") { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
    )
}

@Composable
private fun DialogChoice(label: String, summary: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp), color = Color.Transparent) {
        Column(Modifier.heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 16.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
