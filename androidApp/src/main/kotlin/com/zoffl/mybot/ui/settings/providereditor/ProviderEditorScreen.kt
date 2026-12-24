package com.zoffl.mybot.ui.settings.providereditor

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
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthInputKind
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.message
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.mybot.ui.viewModelArguments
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
    val busy = ready.activity != ProviderEditorActivity.Idle
    val connecting = ready.keyPrompt == ProviderKeyPrompt.Waiting || ready.keyPrompt is ProviderKeyPrompt.Active
    val canChooseMethod = !busy && !ready.draftConnected && !connecting
    val defaultSelectable = !busy && ready.defaultRequirement == ProviderDefaultRequirement.Optional
    val activeOrPreparedPrompt = when (val prompt = ready.keyPrompt) {
        is ProviderKeyPrompt.Prepared -> prompt.prompt
        is ProviderKeyPrompt.Active -> prompt.prompt
        ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting, is ProviderKeyPrompt.PreviewFailed -> null
    }
    val promptSubmitting = (ready.keyPrompt as? ProviderKeyPrompt.Active)?.submitting == true
    val canConnect = !busy && ready.selectedMethod.interactive && !ready.draftConnected &&
        ready.keyPrompt != ProviderKeyPrompt.Waiting && !promptSubmitting &&
        (activeOrPreparedPrompt == null || (activeOrPreparedPrompt is AuthPrompt.Input &&
            (activeOrPreparedPrompt.kind != AuthInputKind.Secret || keyAnswer.isNotBlank())))

    Text(ready.providerName, style = MaterialTheme.typography.headlineMedium)
    if (ready.methods.size > 1) {
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            ready.methods.forEach { option ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(option.selected, enabled = canChooseMethod, role = Role.RadioButton, onClick = {
                            if (canChooseMethod && !option.selected) onSelectMethod(option.id)
                        }),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = option.selected, onClick = null, enabled = canChooseMethod)
                    Text(
                        when (option.id) {
                            "oauth" -> stringResource(R.string.provider_editor_method_oauth)
                            "api_key" -> stringResource(R.string.provider_editor_method_api_key)
                            else -> option.name
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
    Column(Modifier.fillMaxWidth().animateContentSize()) {
        if (ready.selectedMethod.interactive) {
            if (activeOrPreparedPrompt != null) {
                ProviderAuthPrompt(
                    prompt = activeOrPreparedPrompt,
                    answer = keyAnswer,
                    onEdit = onEditKeyAnswer,
                    onSubmit = onSubmitApiKey,
                    onChoose = onChooseKeyOption,
                    label = stringResource(
                        if (activeOrPreparedPrompt is AuthPrompt.Input && activeOrPreparedPrompt.kind == AuthInputKind.Secret) {
                            R.string.common_api_key
                        } else {
                            R.string.provider_auth_response_label
                        },
                    ),
                    enabled = !busy && !promptSubmitting,
                )
            }
            if (activeOrPreparedPrompt !is AuthPrompt.Select) {
                AppOutlinedButton(
                    onClick = {
                        if (ready.selectedMethod.id == "api_key") onSubmitApiKey()
                        else onStartInteractiveAuth(ready.selectedMethod.id)
                    },
                    enabled = canConnect,
                    modifier = if (activeOrPreparedPrompt != null) Modifier.padding(top = 24.dp) else Modifier,
                ) {
                    LoadingButtonContent(ready.keyPrompt == ProviderKeyPrompt.Waiting || promptSubmitting) {
                        Text(stringResource(R.string.provider_editor_connect))
                    }
                }
            }
        } else {
            Text(ready.selectedMethod.name, style = MaterialTheme.typography.bodyLarge)
        }
    }
    val status = if (ready.draftConnected) stringResource(R.string.common_connected) else ready.selectedMethod.status
    if (!status.isNullOrBlank()) Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Surface(
        modifier = Modifier.toggleable(
            value = ready.useAsDefault,
            enabled = defaultSelectable,
            role = Role.Switch,
            onValueChange = { if (defaultSelectable) onToggleDefault(it) },
        ),
        shape = RoundedCornerShape(24.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.provider_editor_default_toggle), Modifier.weight(1f))
            Switch(checked = ready.useAsDefault, onCheckedChange = null, enabled = defaultSelectable)
        }
    }
    Text(
        stringResource(
            when (ready.defaultRequirement) {
                ProviderDefaultRequirement.CurrentDefault -> R.string.provider_editor_default_current
                ProviderDefaultRequirement.FirstProvider -> R.string.provider_editor_default_first
                ProviderDefaultRequirement.Optional -> R.string.provider_editor_default_hint
            },
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val visibleError = ready.error ?: (ready.keyPrompt as? ProviderKeyPrompt.PreviewFailed)?.error
    visibleError?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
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
