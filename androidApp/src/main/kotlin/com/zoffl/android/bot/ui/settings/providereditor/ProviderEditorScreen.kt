package com.zoffl.android.bot.ui.settings.providereditor

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.message
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.components.TopBarLoadingSlot
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.android.bot.ui.viewModelArguments
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderEditorScreen(
    destination: ProviderRoute.Editor,
    onBack: () -> Unit,
    onAuthenticate: (ProviderRoute.Authentication) -> Unit,
    onSaved: () -> Unit,
    model: ProviderEditorViewModel = koinViewModel(extras = viewModelArguments {
        putString("provider", destination.provider)
    }),
) {
    val state by model.state.collectAsState()
    val current = state
    val ready = current as? ProviderEditorUiState.Ready
    val promptKey = when (val prompt = ready?.keyPrompt) {
        is ProviderKeyPrompt.Prepared -> "prepared:${prompt.prompt.message}"
        is ProviderKeyPrompt.Active -> "active:${prompt.id}"
        ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting, is ProviderKeyPrompt.PreviewFailed, null -> null
    }
    var keyAnswer by remember(promptKey, ready?.selectedMethod?.id) { mutableStateOf("") }

    val loading = current is ProviderEditorUiState.Loading
    val activity = when (current) {
        is ProviderEditorUiState.Ready -> current.activity
        is ProviderEditorUiState.Unavailable -> current.activity
        ProviderEditorUiState.Discarding -> ProviderEditorActivity.Discarding
        ProviderEditorUiState.Loading, ProviderEditorUiState.Saved, ProviderEditorUiState.Discarded -> ProviderEditorActivity.Idle
    }
    val saving = activity == ProviderEditorActivity.Saving
    val discarding = activity == ProviderEditorActivity.Discarding
    val leaving = saving || discarding || current is ProviderEditorUiState.Saved || current is ProviderEditorUiState.Discarded
    val hasChanges = ready != null && (
        ready.draftConnected ||
            keyAnswer.isNotEmpty() ||
            (ready.defaultRequirement == ProviderDefaultRequirement.Optional && ready.useAsDefault)
        )
    var showDiscardDialog by rememberSaveable(destination.provider, hasChanges) { mutableStateOf(false) }
    val canSave = ready != null && ready.activity == ProviderEditorActivity.Idle && (
        (ready.selectedMethod.interactive && ready.draftConnected) ||
            (ready.selectedMethod.configured && when (ready.keyPrompt) {
                ProviderKeyPrompt.Idle, is ProviderKeyPrompt.PreviewFailed -> true
                is ProviderKeyPrompt.Prepared -> keyAnswer.isEmpty()
                ProviderKeyPrompt.Waiting, is ProviderKeyPrompt.Active -> false
            })
        )

    fun performDiscard() {
        if (leaving) return
        showDiscardDialog = false
        model.discard()
    }

    fun requestBack() {
        if (leaving) return
        if (hasChanges) showDiscardDialog = true else performDiscard()
    }

    BackHandler(enabled = current !is ProviderEditorUiState.Saved && current !is ProviderEditorUiState.Discarded, onBack = ::requestBack)
    LifecycleResumeEffect(current) {
        when (current) {
            ProviderEditorUiState.Saved -> onSaved()
            ProviderEditorUiState.Discarded -> onBack()
            else -> Unit
        }
        onPauseOrDispose { }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(if (ready?.configured == true) R.string.provider_editor_edit_title else R.string.providers_add),
                        fontSize = 22.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    AppIconButton(onClick = ::requestBack, enabled = !leaving) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
                    }
                },
                actions = { TopBarLoadingSlot(loading) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        bottomBar = {
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                AppOutlinedButton(
                    onClick = ::requestBack,
                    enabled = !leaving,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { LoadingButtonContent(discarding) { Text(stringResource(R.string.common_cancel)) } }
                Button(
                    onClick = model::save,
                    enabled = canSave,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { LoadingButtonContent(saving) { Text(stringResource(R.string.common_save)) } }
            }
        },
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            when (current) {
                ProviderEditorUiState.Loading, ProviderEditorUiState.Discarding, ProviderEditorUiState.Saved, ProviderEditorUiState.Discarded -> Unit
                is ProviderEditorUiState.Unavailable -> Text(current.error.asString(), color = MaterialTheme.colorScheme.error)
                is ProviderEditorUiState.Ready -> ProviderEditorReadyContent(
                    ready = current,
                    keyAnswer = keyAnswer,
                    onEditKeyAnswer = { keyAnswer = it },
                    onSelectMethod = { methodId ->
                        keyAnswer = ""
                        model.selectMethod(methodId)
                    },
                    onSubmitApiKey = { model.submitApiKey(keyAnswer) },
                    onChooseKeyOption = model::chooseKeyOption,
                    onStartInteractiveAuth = { methodId ->
                        model.clearError()
                        onAuthenticate(ProviderRoute.Authentication(destination.provider, methodId, current.draftId))
                    },
                    onToggleDefault = model::setUseAsDefault,
                )
            }
        }
    }
    if (showDiscardDialog && hasChanges && !leaving) {
        ProviderEditorDiscardModal(
            onDismiss = { showDiscardDialog = false },
            onConfirm = ::performDiscard,
        )
    }
}

@Composable
private fun activeOrPreparedPromptOf(keyPrompt: ProviderKeyPrompt): AuthPrompt? = when (keyPrompt) {
    is ProviderKeyPrompt.Prepared -> keyPrompt.prompt
    is ProviderKeyPrompt.Active -> keyPrompt.prompt
    ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting, is ProviderKeyPrompt.PreviewFailed -> null
}

private fun isPromptConnectable(prompt: AuthPrompt?, keyAnswer: String): Boolean {
    if (prompt == null) return true
    if (prompt !is AuthPrompt.Input) return false
    return prompt.kind != AuthInputKind.Secret || keyAnswer.isNotBlank()
}

private fun canConnectReady(ready: ProviderEditorUiState.Ready, prompt: AuthPrompt?, keyAnswer: String): Boolean {
    if (!isConnectAvailable(ready)) return false
    return !isPromptBusy(ready.keyPrompt) && isPromptConnectable(prompt, keyAnswer)
}

private fun isConnectAvailable(ready: ProviderEditorUiState.Ready): Boolean =
    ready.activity == ProviderEditorActivity.Idle && ready.selectedMethod.interactive && !ready.draftConnected

private fun isPromptBusy(keyPrompt: ProviderKeyPrompt): Boolean =
    keyPrompt == ProviderKeyPrompt.Waiting || (keyPrompt as? ProviderKeyPrompt.Active)?.submitting == true

private fun isMethodSelectorEnabled(ready: ProviderEditorUiState.Ready): Boolean =
    ready.activity == ProviderEditorActivity.Idle && !ready.draftConnected && !isKeyPromptConnecting(ready.keyPrompt)

private fun isKeyPromptConnecting(keyPrompt: ProviderKeyPrompt): Boolean =
    keyPrompt == ProviderKeyPrompt.Waiting || keyPrompt is ProviderKeyPrompt.Active

private fun isDefaultSwitchEnabled(ready: ProviderEditorUiState.Ready): Boolean =
    ready.activity == ProviderEditorActivity.Idle && ready.defaultRequirement == ProviderDefaultRequirement.Optional

private fun visibleEditorErrorOf(ready: ProviderEditorUiState.Ready): UiText? =
    ready.error ?: (ready.keyPrompt as? ProviderKeyPrompt.PreviewFailed)?.error

@Composable
private fun providerMethodLabel(option: ProviderMethodOption): String = when (option.id) {
    "oauth" -> stringResource(R.string.provider_editor_method_oauth)
    "api_key" -> stringResource(R.string.provider_editor_method_api_key)
    else -> option.name
}

@Composable
private fun providerDefaultHint(requirement: ProviderDefaultRequirement): String = stringResource(
    when (requirement) {
        ProviderDefaultRequirement.CurrentDefault -> R.string.provider_editor_default_current
        ProviderDefaultRequirement.FirstProvider -> R.string.provider_editor_default_first
        ProviderDefaultRequirement.Optional -> R.string.provider_editor_default_hint
    },
)

@Composable
private fun ProviderEditorReadyContent(
    ready: ProviderEditorUiState.Ready,
    keyAnswer: String,
    onEditKeyAnswer: (String) -> Unit,
    onSelectMethod: (String) -> Unit,
    onSubmitApiKey: () -> Unit,
    onChooseKeyOption: (String) -> Unit,
    onStartInteractiveAuth: (String) -> Unit,
    onToggleDefault: (Boolean) -> Unit,
) {
    Text(ready.providerName, style = MaterialTheme.typography.headlineMedium)
    if (ready.methods.size > 1) {
        ProviderMethodSelector(
            methods = ready.methods,
            enabled = isMethodSelectorEnabled(ready),
            onSelectMethod = onSelectMethod,
        )
    }
    ProviderConnectionSection(
        ready = ready,
        busy = ready.activity != ProviderEditorActivity.Idle,
        keyAnswer = keyAnswer,
        onEditKeyAnswer = onEditKeyAnswer,
        onSubmitApiKey = onSubmitApiKey,
        onChooseKeyOption = onChooseKeyOption,
        onStartInteractiveAuth = onStartInteractiveAuth,
    )
    ProviderStatusLine(ready)
    ProviderDefaultSwitch(
        checked = ready.useAsDefault,
        enabled = isDefaultSwitchEnabled(ready),
        onToggleDefault = onToggleDefault,
    )
    Text(
        providerDefaultHint(ready.defaultRequirement),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    visibleEditorErrorOf(ready)?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun ProviderMethodSelector(
    methods: List<ProviderMethodOption>,
    enabled: Boolean,
    onSelectMethod: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        methods.forEach { option ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(option.selected, enabled = enabled, role = Role.RadioButton, onClick = {
                        if (enabled && !option.selected) onSelectMethod(option.id)
                    }),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = option.selected, onClick = null, enabled = enabled)
                Text(providerMethodLabel(option), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun ProviderConnectionSection(
    ready: ProviderEditorUiState.Ready,
    busy: Boolean,
    keyAnswer: String,
    onEditKeyAnswer: (String) -> Unit,
    onSubmitApiKey: () -> Unit,
    onChooseKeyOption: (String) -> Unit,
    onStartInteractiveAuth: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        if (!ready.selectedMethod.interactive) {
            Text(ready.selectedMethod.name, style = MaterialTheme.typography.bodyLarge)
            return@Column
        }
        val prompt = activeOrPreparedPromptOf(ready.keyPrompt)
        val promptBusy = isPromptBusy(ready.keyPrompt)
        ProviderConnectionPrompt(prompt, keyAnswer, !busy && !promptBusy, onEditKeyAnswer, onSubmitApiKey, onChooseKeyOption)
        if (prompt !is AuthPrompt.Select) {
            ProviderConnectButton(
                ready = ready,
                prompt = prompt,
                keyAnswer = keyAnswer,
                loading = promptBusy,
                onSubmitApiKey = onSubmitApiKey,
                onStartInteractiveAuth = onStartInteractiveAuth,
            )
        }
    }
}

@Composable
private fun ProviderConnectionPrompt(
    prompt: AuthPrompt?,
    keyAnswer: String,
    enabled: Boolean,
    onEditKeyAnswer: (String) -> Unit,
    onSubmitApiKey: () -> Unit,
    onChooseKeyOption: (String) -> Unit,
) {
    if (prompt == null) return
    ProviderAuthPrompt(
        prompt = prompt,
        answer = keyAnswer,
        onEdit = onEditKeyAnswer,
        onSubmit = onSubmitApiKey,
        onChoose = onChooseKeyOption,
        label = stringResource(providerPromptLabelRes(prompt)),
        enabled = enabled,
    )
}

@Composable
private fun ProviderConnectButton(
    ready: ProviderEditorUiState.Ready,
    prompt: AuthPrompt?,
    keyAnswer: String,
    loading: Boolean,
    onSubmitApiKey: () -> Unit,
    onStartInteractiveAuth: (String) -> Unit,
) {
    AppOutlinedButton(
        onClick = {
            if (ready.selectedMethod.id == "api_key") onSubmitApiKey()
            else onStartInteractiveAuth(ready.selectedMethod.id)
        },
        enabled = canConnectReady(ready, prompt, keyAnswer),
        modifier = if (prompt != null) Modifier.padding(top = 24.dp) else Modifier,
    ) {
        LoadingButtonContent(loading) {
            Text(stringResource(R.string.provider_editor_connect))
        }
    }
}

private fun providerPromptLabelRes(prompt: AuthPrompt): Int =
    if (prompt is AuthPrompt.Input && prompt.kind == AuthInputKind.Secret) R.string.common_api_key
    else R.string.provider_auth_response_label

@Composable
private fun ProviderStatusLine(ready: ProviderEditorUiState.Ready) {
    val status = if (ready.draftConnected) stringResource(R.string.common_connected) else ready.selectedMethod.status
    if (!status.isNullOrBlank()) Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ProviderDefaultSwitch(
    checked: Boolean,
    enabled: Boolean,
    onToggleDefault: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = { if (enabled) onToggleDefault(it) },
        ),
        shape = RoundedCornerShape(24.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.provider_editor_default_toggle), Modifier.weight(1f))
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
private fun ProviderEditorDiscardModal(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.common_discard_changes_title)) },
        text = { Text(stringResource(R.string.common_discard_changes_message)) },
        dismissButton = { AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_keep_editing)) } },
        confirmButton = { AppOutlinedButton(onClick = onConfirm) { Text(stringResource(R.string.common_discard)) } },
    )
}
