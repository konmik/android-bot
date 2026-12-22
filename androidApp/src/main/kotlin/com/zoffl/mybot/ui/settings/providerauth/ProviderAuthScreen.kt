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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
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
    val state by model.state.collectAsState()
    val active = state as? ProviderAuthUiState.Active
    val scope = rememberCoroutineScope()
    var response by remember(active?.prompt) { mutableStateOf("") }
    var linkError by remember(active?.url, active?.userCode) { mutableStateOf<String?>(null) }
    var copyStatus by remember(active?.url, active?.userCode) { mutableStateOf<String?>(null) }
    var cancelling by remember { mutableStateOf(false) }
    var cancelError by remember { mutableStateOf<String?>(null) }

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
        scope.launch {
            when (val result = model.copy(value)) {
                is Result.Success -> copyStatus = message
                is Result.Failure -> linkError = result.error
            }
        }
    }

    val finished = state is ProviderAuthUiState.Finished
    BackHandler(enabled = destination.draftId != null, onBack = cancel)
    LifecycleResumeEffect(finished) {
        if (finished) onComplete()
        onPauseOrDispose { }
    }
    val visibleError = cancelError ?: (state as? ProviderAuthUiState.Failed)?.error ?: active?.error
    val displayedLinkError = linkError ?: active?.linkError
    val starting = state is ProviderAuthUiState.Starting
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Sign in", fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    AppIconButton(onClick = cancel, enabled = !cancelling) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TopBarLoadingSlot(starting, label = "Connecting", testTag = "loading-layer")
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
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                AppOutlinedButton(onClick = cancel, enabled = !cancelling) {
                    LoadingButtonContent(cancelling) { Text("Cancel") }
                }
                Button(
                    onClick = { model.respond(response) },
                    enabled = !cancelling && active?.prompt != null && active.prompt.type != "select",
                ) { Text("Continue") }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Text(state.providerName, style = MaterialTheme.typography.headlineMedium)
                visibleError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (active != null) {
                    ActiveProviderAuthContent(
                        active = active,
                        response = response,
                        copyStatus = copyStatus,
                        displayedLinkError = displayedLinkError,
                        onOpenBrowser = { url ->
                            active.userCode?.let { copyValue(it, "Code copied to clipboard") }
                            scope.launch {
                                val result = model.openBrowser(url)
                                if (result is Result.Failure) linkError = result.error
                            }
                        },
                        onCopyUrl = { url -> copyValue(url, "URL copied to clipboard") },
                        onEditResponse = { response = it },
                        onSubmitResponse = { model.respond(response) },
                        onChooseOption = { optionId -> model.choose(optionId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveProviderAuthContent(
    active: ProviderAuthUiState.Active,
    response: String,
    copyStatus: String?,
    displayedLinkError: String?,
    onOpenBrowser: (String) -> Unit,
    onCopyUrl: (String) -> Unit,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    active.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    active.userCode?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
    active.url?.let { url ->
        ProviderAuthUrlSection(
            url = url,
            onOpenBrowser = { onOpenBrowser(url) },
            onCopyUrl = { onCopyUrl(url) },
        )
    }
    ProviderAuthPromptSection(
        prompt = active.prompt,
        response = response,
        copyStatus = copyStatus,
        displayedLinkError = displayedLinkError,
        onEditResponse = onEditResponse,
        onSubmitResponse = onSubmitResponse,
        onChooseOption = onChooseOption,
    )
}

@Composable
private fun ProviderAuthUrlSection(
    url: String,
    onOpenBrowser: () -> Unit,
    onCopyUrl: () -> Unit,
) {
    Text(
        url,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppOutlinedButton(onClick = onOpenBrowser) { Text("Open browser") }
        AppOutlinedButton(onClick = onCopyUrl) { Text("Copy URL") }
    }
}

@Composable
private fun ProviderAuthPromptSection(
    prompt: AuthPrompt?,
    response: String,
    copyStatus: String?,
    displayedLinkError: String?,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    copyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    displayedLinkError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    prompt?.let { activePrompt ->
        ProviderAuthPrompt(
            prompt = activePrompt,
            answer = response,
            onEdit = onEditResponse,
            onSubmit = onSubmitResponse,
            onChoose = onChooseOption,
        )
    }
}
