package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProvidersSection(
    load: suspend () -> ProviderCatalog,
    login: suspend (String, String) -> ProviderCatalog,
    setDefault: suspend (ModelRef) -> ProviderCatalog,
    auth: ProviderAuthState,
    respond: (String, String) -> Unit,
    cancelAuth: () -> Unit,
    onSaving: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    var catalog by remember { mutableStateOf(ProviderCatalog()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var providersOpen by remember { mutableStateOf(false) }
    var modelsOpen by remember { mutableStateOf(false) }
    var selectedProvider by remember { mutableStateOf<String?>(null) }
    var search by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun run(action: suspend () -> ProviderCatalog) {
        loading = true
        error = null
        onSaving(true)
        scope.launch {
            try { catalog = action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = "Could not update provider settings." }
            finally { loading = false; onSaving(false) }
        }
    }
    LaunchedEffect(Unit) {
        try { catalog = load() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = "Could not load providers." }
        finally { loading = false }
    }
    Text("Providers", style = MaterialTheme.typography.titleLarge)
    if (loading && !auth.running) Text("Loading provider settings...")
    catalog.providers.filter { it.authenticated }.forEach { Text("${it.name} - authenticated") }
    Button(onClick = { providersOpen = true }, enabled = enabled && !loading) { Text("Authenticate provider") }
    Text("Default model", style = MaterialTheme.typography.titleLarge)
    Text(catalog.defaultModel?.let { ref -> "${catalog.models.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${ref.provider}" } ?: "Choose a default model.")
    Button(onClick = { modelsOpen = true }, enabled = enabled && !loading && catalog.models.isNotEmpty()) { Text("Choose default model") }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (error != null) TextButton(onClick = { run(load) }, enabled = enabled && !loading) { Text("Retry") }
    if (providersOpen) AlertDialog(
        onDismissRequest = { providersOpen = false },
        title = { Text("Authenticate provider") },
        text = {
            Column {
                OutlinedTextField(search, { search = it }, label = { Text("Search providers") }, singleLine = true)
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(catalog.providers.filter { it.name.contains(search, true) || it.id.contains(search, true) }, key = { it.id }) { provider ->
                        TextButton(onClick = { selectedProvider = provider.id; providersOpen = false }, modifier = Modifier.fillMaxWidth()) { Text(provider.name) }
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
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (provider.methods.isEmpty()) Text("This provider uses credentials supplied by its environment.")
                    provider.methods.forEach { method -> Button(onClick = {
                        selectedProvider = null
                        run { login(provider.id, method.id) }
                    }) { Text(method.name) } }
                }
            },
            confirmButton = { TextButton(onClick = { selectedProvider = null }) { Text("Cancel") } },
        )
    } }
    if (modelsOpen) ModelPicker(catalog.models, catalog.defaultModel, onSelect = { ref -> modelsOpen = false; run { setDefault(ref) } }, onDismiss = { modelsOpen = false })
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                auth.message?.let { Text(it) }
                auth.url?.let { url ->
                    Text(url)
                    TextButton(onClick = {
                        try { uri.openUri(url) } catch (_: Exception) { linkError = "Could not open the browser." }
                    }) { Text("Open browser") }
                }
                linkError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                auth.prompt?.let { prompt ->
                    Text(prompt.message)
                    if (prompt.type == "select") prompt.options.forEach { option ->
                        TextButton(onClick = { respond(prompt.id, option.id) }) { Text(option.label) }
                    } else OutlinedTextField(
                        value, { value = it },
                        label = { Text(if (prompt.type == "secret") "API key" else "Response") },
                        placeholder = { Text(prompt.placeholder.orEmpty()) },
                        visualTransformation = if (prompt.type == "secret") PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = if (prompt.type == "secret") KeyboardType.Password else KeyboardType.Text),
                        singleLine = true,
                    )
                } ?: Text("Waiting for authentication...")
            }
        },
        confirmButton = {
            TextButton(onClick = { auth.prompt?.let { respond(it.id, value) } }, enabled = auth.prompt != null && auth.prompt.type != "select") { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
    )
}
