package com.zoffl.mybot.ui.settings.providerauth

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.createSavedStateHandle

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
import androidx.compose.ui.Modifier
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.ui.settings.components.ProviderChoice

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderAuthScreen(destination: com.zoffl.mybot.ui.settings.ProviderRoute.Authentication,
    onBack: () -> Unit, onComplete: () -> Unit,
    sessions: com.zoffl.mybot.settings.ProviderSessions = koinInject(),
    service: AppStateService = koinInject(), context: Context = LocalContext.current,
    model: ProviderAuthViewModel = viewModel { ProviderAuthViewModel(sessions, service, AndroidProviderInteraction(context.applicationContext), destination.provider, destination.method, savedState = createSavedStateHandle()) }) {
    val state by model.state.collectAsState()
    val auth = state.auth
    androidx.lifecycle.compose.LifecycleResumeEffect(state.finished) {
        if (state.finished) onComplete()
        onPauseOrDispose { }
    }
    val providerName = state.providerName
    val value = if (state.promptId == auth.prompt?.id) state.response else ""
    val linkError = state.linkError
    val copyStatus = state.copyStatus.takeIf { state.url == auth.url && state.userCode == auth.userCode }
    val starting = auth.url == null && auth.userCode == null && auth.prompt == null
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            TopAppBar(
                title = { Text("Login to $providerName", fontSize = 22.sp) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
        bottomBar = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onBack) { Text("Cancel") }
                Button(onClick = { model.respond() },
                    enabled = auth.prompt != null && auth.prompt.type != "select") { Text("Continue") }
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!starting) auth.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            auth.userCode?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
            auth.url?.let { url ->
                Text(url, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        auth.userCode?.let(model::copyCode)
                        model.openBrowser(url)
                    }) { Text("Open browser") }
                    TextButton(onClick = { model.copyUrl(url) }) { Text("Copy URL") }
                }
            }
            copyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            linkError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            auth.prompt?.let { prompt ->
                Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
                if (prompt.type == "select") prompt.options.forEach { option ->
                    ProviderChoice(option.label) { model.choose(prompt.id, option.id) }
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
                    keyboardActions = KeyboardActions(onDone = { model.respond() }),
                    singleLine = true,
                )
            } ?: if (starting && state.error == null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(auth.message ?: "Starting sign-in...", style = MaterialTheme.typography.bodyMedium)
                }
            } else Text("Waiting for authentication...", style = MaterialTheme.typography.bodyMedium)
        }
    }
}
