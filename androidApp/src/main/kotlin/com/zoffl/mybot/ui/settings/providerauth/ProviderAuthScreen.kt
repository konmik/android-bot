package com.zoffl.mybot.ui.settings.providerauth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.mybot.ui.viewModelArguments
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
    val scope = rememberCoroutineScope()
    val stage = state.stage
    val active = stage as? ProviderAuthStage.Active
    var lastActive by remember { mutableStateOf<ProviderAuthStage.Active?>(null) }
    if (active != null) lastActive = active
    var response by remember(active?.prompt?.id) { mutableStateOf("") }
    var openingBrowser by remember { mutableStateOf(false) }
    var copyingUrl by remember { mutableStateOf(false) }

    val cancelling = stage is ProviderAuthStage.Cancelling
    val canCancel = stage !is ProviderAuthStage.Cancelling &&
        stage !is ProviderAuthStage.Cancelled &&
        stage !is ProviderAuthStage.Finished
    val starting = stage is ProviderAuthStage.Starting

    BackHandler(enabled = canCancel || cancelling, onBack = model::cancel)
    LifecycleResumeEffect(stage) {
        when (stage) {
            ProviderAuthStage.Finished -> onComplete()
            ProviderAuthStage.Cancelled -> onBack()
            else -> Unit
        }
        onPauseOrDispose { }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.provider_auth_title), fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    AppIconButton(onClick = model::cancel, enabled = canCancel) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TopBarLoadingSlot(starting, label = stringResource(R.string.provider_auth_connecting))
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
                AppOutlinedButton(onClick = model::cancel, enabled = canCancel) {
                    LoadingButtonContent(cancelling) { Text(stringResource(R.string.common_cancel)) }
                }
                Button(
                    onClick = { model.respond(response) },
                    enabled = !cancelling && active?.prompt?.let { !it.submitting && it.prompt is AuthPrompt.Input } == true,
                ) { Text(stringResource(R.string.provider_auth_continue)) }
            }
        },
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            state.providerName?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
            when (stage) {
                ProviderAuthStage.Starting, ProviderAuthStage.Cancelled, ProviderAuthStage.Finished -> Unit
                ProviderAuthStage.Cancelling -> lastActive?.let { displayed ->
                    ActiveProviderAuthContent(
                        active = displayed,
                        response = response,
                        enabled = false,
                        openingBrowser = true,
                        copyingUrl = true,
                        onOpenBrowser = {},
                        onCopyUrl = {},
                        onEditResponse = {},
                        onSubmitResponse = {},
                        onChooseOption = {},
                    )
                }
                is ProviderAuthStage.Failed -> Text(stage.error.asString(), color = MaterialTheme.colorScheme.error)
                is ProviderAuthStage.Active -> ActiveProviderAuthContent(
                    active = stage,
                    response = response,
                    enabled = true,
                    openingBrowser = openingBrowser,
                    copyingUrl = copyingUrl,
                    onOpenBrowser = {
                        val url = stage.urlAction?.url ?: return@ActiveProviderAuthContent
                        if (openingBrowser) return@ActiveProviderAuthContent
                        openingBrowser = true
                        scope.launch {
                            try {
                                model.openBrowser(url, stage.userCode)
                            } finally {
                                openingBrowser = false
                            }
                        }
                    },
                    onCopyUrl = {
                        val url = stage.urlAction?.url ?: return@ActiveProviderAuthContent
                        if (copyingUrl) return@ActiveProviderAuthContent
                        copyingUrl = true
                        scope.launch {
                            try {
                                model.copyUrl(url, stage.userCode)
                            } finally {
                                copyingUrl = false
                            }
                        }
                    },
                    onEditResponse = { response = it },
                    onSubmitResponse = { model.respond(response) },
                    onChooseOption = { optionId -> model.choose(optionId) },
                )
            }
        }
    }
}

@Composable
private fun ActiveProviderAuthContent(
    active: ProviderAuthStage.Active,
    response: String,
    enabled: Boolean,
    openingBrowser: Boolean,
    copyingUrl: Boolean,
    onOpenBrowser: () -> Unit,
    onCopyUrl: () -> Unit,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    active.prompt?.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
    active.message?.let { Text(it.asString(), style = MaterialTheme.typography.bodyMedium) }
    active.userCode?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
    active.urlAction?.let { urlAction ->
        ProviderAuthUrlContent(
            urlAction = urlAction,
            browserEnabled = enabled && !openingBrowser,
            copyEnabled = enabled && !copyingUrl,
            onOpenBrowser = onOpenBrowser,
            onCopyUrl = onCopyUrl,
        )
    }
    active.prompt?.let { promptState ->
        ProviderAuthPromptSection(
            prompt = promptState.prompt,
            response = response,
            enabled = enabled && !promptState.submitting,
            onEditResponse = onEditResponse,
            onSubmitResponse = onSubmitResponse,
            onChooseOption = onChooseOption,
        )
    }
}

@Composable
private fun ProviderAuthUrlContent(
    urlAction: ProviderAuthUrlState,
    browserEnabled: Boolean,
    copyEnabled: Boolean,
    onOpenBrowser: () -> Unit,
    onCopyUrl: () -> Unit,
) {
    Text(
        urlAction.url,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppOutlinedButton(onClick = onOpenBrowser, enabled = browserEnabled) { Text(stringResource(R.string.provider_auth_open_browser)) }
        AppOutlinedButton(onClick = onCopyUrl, enabled = copyEnabled) { Text(stringResource(R.string.provider_auth_copy_url)) }
    }
    when (val feedback = urlAction.copyFeedback) {
        is ProviderAuthCopyFeedback.Copied -> Text(feedback.message.asString(), style = MaterialTheme.typography.bodySmall)
        is ProviderAuthCopyFeedback.Failed -> Text(
            feedback.error.asString(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        null -> Unit
    }
    urlAction.browserError?.let {
        Text(it.asString(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun ProviderAuthPromptSection(
    prompt: AuthPrompt,
    response: String,
    enabled: Boolean,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    ProviderAuthPrompt(
        prompt = prompt,
        answer = response,
        onEdit = onEditResponse,
        onSubmit = onSubmitResponse,
        onChoose = onChooseOption,
        enabled = enabled,
    )
}
