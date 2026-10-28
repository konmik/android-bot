package com.zoffl.mybot.ui.settings.providerauth

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.settings.AuthResponse
import com.zoffl.mybot.ui.settings.providers.ProviderChoice
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderAuthScreen(destination: com.zoffl.mybot.ui.settings.providers.ProviderRoute.Authentication, respond: AuthResponse, cancel: () -> Unit,
    service: AppStateService = koinInject(), context: Context = LocalContext.current,
    model: ProviderAuthViewModel = viewModel { ProviderAuthViewModel(service, AndroidProviderInteraction(context.applicationContext)) }) {
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val auth = appState.providerAuth
    val providerName = appState.settingsCatalog?.providers?.firstOrNull { it.id == destination.provider }?.name ?: destination.provider
    val value = if (state.promptId == auth.prompt?.id) state.response else ""
    val linkError = state.linkError
    val copyStatus = state.copyStatus.takeIf { state.url == auth.url && state.userCode == auth.userCode }
    val scope = rememberCoroutineScope()
    val starting = auth.url == null && auth.userCode == null && auth.prompt == null
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            TopAppBar(
                title = { Text("Login to $providerName", fontSize = 22.sp) },
                navigationIcon = { IconButton(onClick = cancel) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        bottomBar = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = cancel) { Text("Cancel") }
                Button(onClick = { model.respond(respond) },
                    enabled = auth.prompt != null && auth.prompt.type != "select") { Text("Continue") }
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            if (!starting) auth.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            auth.userCode?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
            auth.url?.let { url ->
                Text(url, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        auth.userCode?.let { code -> scope.launch {
                            model.copyCode(code)
                        } }
                        model.openBrowser(url)
                    }) { Text("Open browser") }
                    TextButton(onClick = { scope.launch {
                        model.copyUrl(url)
                    } }) { Text("Copy URL") }
                }
            }
            copyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            linkError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            auth.prompt?.let { prompt ->
                Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
                if (prompt.type == "select") prompt.options.forEach { option ->
                    ProviderChoice(option.label) { respond(prompt.id, option.id) }
                } else OutlinedTextField(
                    value = value,
                    onValueChange = { model.editResponse(it) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(4.dp),
                    label = { Text("Response") },
                    placeholder = { Text(prompt.placeholder.orEmpty()) },
                    visualTransformation = if (prompt.type == "secret") PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = if (prompt.type == "secret") KeyboardType.Password else KeyboardType.Text,
                        imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { model.respond(respond) }),
                    singleLine = true,
                )
            } ?: if (starting) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(auth.message ?: "Starting sign-in...", style = MaterialTheme.typography.bodyMedium)
                }
            } else Text("Waiting for authentication...", style = MaterialTheme.typography.bodyMedium)
        }
    }
}
