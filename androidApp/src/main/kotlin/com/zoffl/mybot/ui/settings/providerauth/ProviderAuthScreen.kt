package com.zoffl.mybot.ui.settings.providerauth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderAuthScreen(
    destination: ProviderRoute.Authentication,
    onBack: () -> Unit,
    onComplete: () -> Unit,
    model: ProviderAuthViewModel = koinViewModel(extras = viewModelArguments {
        putString("provider", destination.provider)
        putString("method", destination.method)
        destination.draftId?.let { putString("draft-id", it) }
    }),
) {
    LaunchedEffect(model) { model.signIn() }
    val state by model.state.collectAsState()
    val auth = state.auth
    val scope = rememberCoroutineScope()
    var response by remember(auth.prompt?.id) { mutableStateOf("") }
    var linkError by remember(auth.url, auth.userCode) { mutableStateOf<String?>(null) }
    var copyStatus by remember(auth.url, auth.userCode) { mutableStateOf<String?>(null) }
    var cancelling by remember { mutableStateOf(false) }
    var cancelError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(auth.url, auth.eventType) {
        if (auth.eventType == "auth_url") {
            val url = auth.url ?: return@LaunchedEffect
            val result = model.openBrowser(url)
            if (result is Result.Failure) linkError = result.error
        }
    }

    val cancel: () -> Unit = {
        if (!cancelling) {
            cancelling = true
            cancelError = null
            scope.launch {
                when (val result = model.cancel()) {
                    is Result.Success -> onBack()
                    is Result.Failure -> {
                        cancelError = result.error
                        cancelling = false
                    }
                }
            }
        }
    }

    fun copyValue(value: String, message: String) {
        val targetUrl = auth.url
        val targetCode = auth.userCode
        scope.launch {
            when (val result = model.copy(value)) {
                is Result.Success -> if (model.state.value.auth.url == targetUrl && model.state.value.auth.userCode == targetCode) {
                    copyStatus = message
                }
                is Result.Failure -> linkError = result.error
            }
        }
    }

    BackHandler(enabled = destination.draftId != null, onBack = cancel)
    LifecycleResumeEffect(state.finished) {
        if (state.finished) onComplete()
        onPauseOrDispose { }
    }
    val visibleError = cancelError ?: state.error
    val starting = auth.url == null && auth.userCode == null && auth.prompt == null
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Login to ${state.providerName}", fontSize = 22.sp) },
                navigationIcon = {
                    IconButton(onClick = cancel, enabled = !cancelling) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = cancel, enabled = !cancelling) { Text("Cancel") }
                Button(
                    onClick = { auth.prompt?.let { model.respond(it.id, response) } },
                    enabled = !cancelling && auth.prompt != null && auth.prompt.type != "select",
                ) { Text("Continue") }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                visibleError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!starting) auth.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                auth.userCode?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
                auth.url?.let { url ->
                    Text(
                        url,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            auth.userCode?.let { copyValue(it, "Code copied to clipboard") }
                            val result = model.openBrowser(url)
                            if (result is Result.Failure) linkError = result.error
                        }) { Text("Open browser") }
                        TextButton(onClick = { copyValue(url, "URL copied to clipboard") }) { Text("Copy URL") }
                    }
                }
                copyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                linkError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                auth.prompt?.let { prompt ->
                    ProviderAuthPrompt(
                        prompt = prompt,
                        answer = response,
                        onEdit = { response = it },
                        onSubmit = { model.respond(prompt.id, response) },
                        onChoose = { promptId, optionId -> model.choose(promptId, optionId) },
                    )
                }
            }
            LoadingLayer(cancelling || starting && visibleError == null && !state.finished, Modifier.matchParentSize())
        }
    }
}
