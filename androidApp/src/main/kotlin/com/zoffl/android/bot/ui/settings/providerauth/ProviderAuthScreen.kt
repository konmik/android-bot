package com.zoffl.android.bot.ui.settings.providerauth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.components.TopBarLoadingSlot
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.android.bot.ui.viewModelArguments
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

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
    var submitting by remember(active?.prompt?.id, active?.prompt?.error) { mutableStateOf(false) }
    var openingBrowser by remember { mutableStateOf(false) }
    var copyingUrl by remember { mutableStateOf(false) }

    val cancelling = stage is ProviderAuthStage.Cancelling
    val removing = stage is ProviderAuthStage.Removing
    val canCancel = stage !is ProviderAuthStage.Cancelling &&
        stage !is ProviderAuthStage.Removing &&
        stage !is ProviderAuthStage.Cancelled &&
        stage !is ProviderAuthStage.Finished
    val starting = stage is ProviderAuthStage.Starting

    val canSubmit = active?.prompt?.let {
        !submitting &&
            it.prompt is AuthPrompt.Input &&
            (it.prompt.kind != AuthInputKind.Secret || response.isNotBlank())
    } == true

    fun submitResponse() {
        if (!canSubmit || submitting) return
        submitting = true
        if (model.respond(response) is Result.Failure) submitting = false
    }

    fun chooseOption(optionId: String) {
        if (submitting) return
        submitting = true
        if (model.choose(optionId) is Result.Failure) submitting = false
    }

    BackHandler(enabled = canCancel || cancelling || removing, onBack = model::cancel)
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
                if (state.canRemove) {
                    AppOutlinedButton(onClick = model::remove, enabled = canCancel) {
                        Text(stringResource(R.string.common_remove))
                    }
                    Spacer(Modifier.weight(1f))
                }
                AppOutlinedButton(onClick = model::cancel, enabled = canCancel) {
                    LoadingButtonContent(cancelling) { Text(stringResource(R.string.common_cancel)) }
                }
                Button(
                    onClick = ::submitResponse,
                    enabled = canSubmit,
                ) { Text(stringResource(R.string.provider_auth_continue)) }
            }
        },
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            state.providerName?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
            ProviderAuthStageContent(
                stage = stage,
                lastActive = lastActive,
                response = response,
                submitting = submitting,
                openingBrowser = openingBrowser,
                copyingUrl = copyingUrl,
                onOpenBrowser = { url, userCode ->
                    if (!openingBrowser) {
                        openingBrowser = true
                        scope.launch {
                            try {
                                model.openBrowserAndCopyCode(url, userCode)
                            } finally {
                                openingBrowser = false
                            }
                        }
                    }
                },
                onCopyUrl = { url ->
                    if (!copyingUrl) {
                        copyingUrl = true
                        scope.launch {
                            try {
                                model.copyUrl(url)
                            } finally {
                                copyingUrl = false
                            }
                        }
                    }
                },
                onEditResponse = { response = it },
                onSubmitResponse = ::submitResponse,
                onChooseOption = ::chooseOption,
            )
        }
    }
}

@Composable
private fun ProviderAuthStageContent(
    stage: ProviderAuthStage,
    lastActive: ProviderAuthStage.Active?,
    response: String,
    submitting: Boolean,
    openingBrowser: Boolean,
    copyingUrl: Boolean,
    onOpenBrowser: (String, String?) -> Unit,
    onCopyUrl: (String) -> Unit,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    when (stage) {
        ProviderAuthStage.Cancelling, ProviderAuthStage.Removing -> CancellingProviderAuthContent(lastActive, response)
        is ProviderAuthStage.Failed -> Text(stage.error.asString(), color = MaterialTheme.colorScheme.error)
        is ProviderAuthStage.Active -> ActiveProviderAuthContent(
            active = stage,
            response = response,
            enabled = true,
            submitting = submitting,
            openingBrowser = openingBrowser,
            copyingUrl = copyingUrl,
            onOpenBrowser = { stage.urlAction?.url?.let { onOpenBrowser(it, stage.userCode) } },
            onCopyUrl = { stage.urlAction?.url?.let(onCopyUrl) },
            onEditResponse = onEditResponse,
            onSubmitResponse = onSubmitResponse,
            onChooseOption = onChooseOption,
        )
        else -> Unit
    }
}

@Composable
private fun CancellingProviderAuthContent(lastActive: ProviderAuthStage.Active?, response: String) {
    if (lastActive == null) return
    ActiveProviderAuthContent(
        active = lastActive,
        response = response,
        enabled = false,
        submitting = true,
        openingBrowser = true,
        copyingUrl = true,
        onOpenBrowser = {},
        onCopyUrl = {},
        onEditResponse = {},
        onSubmitResponse = {},
        onChooseOption = {},
    )
}

private fun isActionEnabled(enabled: Boolean, busy: Boolean): Boolean = enabled and !busy

@Composable
private fun ActiveProviderAuthContent(
    active: ProviderAuthStage.Active,
    response: String,
    enabled: Boolean,
    submitting: Boolean,
    openingBrowser: Boolean,
    copyingUrl: Boolean,
    onOpenBrowser: () -> Unit,
    onCopyUrl: () -> Unit,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    ActiveProviderAuthHeader(active)
    ActiveProviderAuthUrlSection(
        urlAction = active.urlAction,
        enabled = enabled,
        openingBrowser = openingBrowser,
        copyingUrl = copyingUrl,
        onOpenBrowser = onOpenBrowser,
        onCopyUrl = onCopyUrl,
    )
    ActiveProviderAuthPromptSection(
        active.prompt,
        response,
        isActionEnabled(enabled, submitting),
        onEditResponse,
        onSubmitResponse,
        onChooseOption,
    )
}

@Composable
private fun ActiveProviderAuthUrlSection(
    urlAction: ProviderAuthUrlState?,
    enabled: Boolean,
    openingBrowser: Boolean,
    copyingUrl: Boolean,
    onOpenBrowser: () -> Unit,
    onCopyUrl: () -> Unit,
) {
    if (urlAction == null) return
    ProviderAuthUrlContent(
        urlAction = urlAction,
        browserEnabled = isActionEnabled(enabled, openingBrowser),
        copyEnabled = isActionEnabled(enabled, copyingUrl),
        onOpenBrowser = onOpenBrowser,
        onCopyUrl = onCopyUrl,
    )
}

@Composable
private fun ActiveProviderAuthHeader(active: ProviderAuthStage.Active) {
    active.prompt?.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
    active.message?.let { Text(it.asString(), style = MaterialTheme.typography.bodyMedium) }
    active.userCode?.let { Text(it, style = MaterialTheme.typography.headlineMedium) }
}

@Composable
private fun ActiveProviderAuthPromptSection(
    promptState: ProviderAuthPromptState?,
    response: String,
    enabled: Boolean,
    onEditResponse: (String) -> Unit,
    onSubmitResponse: () -> Unit,
    onChooseOption: (String) -> Unit,
) {
    if (promptState == null) return
    val label = if (promptState.prompt is AuthPrompt.Input && promptState.prompt.kind == AuthInputKind.Secret) {
        stringResource(R.string.common_api_key)
    } else {
        stringResource(R.string.provider_auth_response_label)
    }
    ProviderAuthPrompt(
        prompt = promptState.prompt,
        answer = response,
        onEdit = onEditResponse,
        onSubmit = onSubmitResponse,
        onChoose = onChooseOption,
        label = label,
        enabled = enabled,
    )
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
