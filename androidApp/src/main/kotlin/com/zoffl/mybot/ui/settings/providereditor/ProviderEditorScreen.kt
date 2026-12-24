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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthInputKind
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.message
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import kotlinx.coroutines.launch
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
    val scope = rememberCoroutineScope()
    var selectedMethodId by rememberSaveable(destination.provider) { mutableStateOf<String?>(null) }
    var selectedAsDefault by rememberSaveable(destination.provider) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<UiText?>(null) }

    val ready = state as? ProviderEditorUiState.Ready
    val loading = state is ProviderEditorUiState.Loading
    val provider = ready?.provider ?: (state as? ProviderEditorUiState.Loading)?.provider
    val methods = provider?.methods.orEmpty()
    val draftConnected = ready?.draftConnected == true
    val method = methods.firstOrNull { it.id == selectedMethodId } ?: if (draftConnected) null else {
        methods.firstOrNull { it.configured } ?: methods.firstOrNull { it.id == "oauth" } ?: methods.firstOrNull()
    }
    val apiKeySelected = method?.id == "api_key"
    val visiblePrompt = (ready?.keyPrompt ?: ProviderKeyPrompt.Idle).takeIf { apiKeySelected && !draftConnected } ?: ProviderKeyPrompt.Idle
    val activeOrPreparedPrompt = when (visiblePrompt) {
        is ProviderKeyPrompt.Prepared -> visiblePrompt.prompt
        is ProviderKeyPrompt.Active -> visiblePrompt.prompt
        ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting -> null
    }
    val promptKey = when (visiblePrompt) {
        is ProviderKeyPrompt.Prepared -> "prepared:${visiblePrompt.prompt.message}"
        is ProviderKeyPrompt.Active -> "active:${visiblePrompt.prompt.message}"
        ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting -> null
    }
    var keyAnswer by remember(promptKey, method?.id) { mutableStateOf("") }

    val leaving = saving || discarding
    val busy = loading || leaving
    val connecting = visiblePrompt == ProviderKeyPrompt.Waiting || visiblePrompt is ProviderKeyPrompt.Active
    val firstProvider = ready?.firstProvider == true
    val currentDefault = ready?.currentDefault == true
    val requiredDefault = firstProvider || currentDefault
    val useAsDefault = requiredDefault || selectedAsDefault
    val selectable = !busy && !requiredDefault
    val canChooseMethod = !busy && !draftConnected && !connecting
    val hasChanges = draftConnected || keyAnswer.isNotEmpty() || (!requiredDefault && selectedAsDefault)
    val handlesBack = leaving || hasChanges || connecting
    val canConnect = !busy && method?.interactive == true && !draftConnected &&
        visiblePrompt != ProviderKeyPrompt.Waiting &&
        (activeOrPreparedPrompt == null || (activeOrPreparedPrompt is AuthPrompt.Input &&
            (activeOrPreparedPrompt.kind != AuthInputKind.Secret || keyAnswer.isNotBlank())))
    val canSave = !busy && method?.let {
        (it.interactive && draftConnected) || it.configured && when (visiblePrompt) {
            ProviderKeyPrompt.Idle -> true
            ProviderKeyPrompt.Waiting -> false
            is ProviderKeyPrompt.Prepared -> keyAnswer.isEmpty()
            is ProviderKeyPrompt.Active -> false
        }
    } == true

    fun performDiscard() {
        if (leaving) return
        showDiscardDialog = false
        discarding = true
        actionError = null
        scope.launch {
            when (val result = model.discard(draftConnected)) {
                is Result.Success -> onBack()
                is Result.Failure -> {
                    actionError = UiText.Literal(result.error)
                    discarding = false
                }
            }
        }
    }

    fun requestBack() {
        if (leaving) return
        if (hasChanges) showDiscardDialog = true else performDiscard()
    }

    fun launchConnectKey(methodId: String, prepared: PreparedAuthAnswer? = null) {
        scope.launch {
            val res = model.connectApiKey(methodId, prepared)
            if (res is Result.Failure) actionError = res.error
        }
    }

    fun submitActiveKey() {
        val res = model.respond(keyAnswer)
        if (res is Result.Failure) actionError = UiText.Literal(res.error)
    }

    fun chooseActiveOption(optionId: String) {
        val res = model.choose(optionId)
        if (res is Result.Failure) actionError = UiText.Literal(res.error)
    }

    fun chooseIfActive(optionId: String) {
        if (visiblePrompt is ProviderKeyPrompt.Active) chooseActiveOption(optionId)
    }

    fun chooseKeyOption(methodId: String, optionId: String) {
        selectedMethodId = methodId
        if (visiblePrompt is ProviderKeyPrompt.Prepared) {
            launchConnectKey(methodId, PreparedAuthAnswer(visiblePrompt.prompt, optionId))
        } else {
            chooseIfActive(optionId)
        }
    }

    fun dispatchKeySubmit(methodId: String) {
        when (visiblePrompt) {
            is ProviderKeyPrompt.Prepared -> launchConnectKey(methodId, PreparedAuthAnswer(visiblePrompt.prompt, keyAnswer))
            is ProviderKeyPrompt.Active -> submitActiveKey()
            ProviderKeyPrompt.Idle -> launchConnectKey(methodId)
            else -> Unit
        }
    }

    fun submitKey() {
        if (!canConnect) return
        selectedMethodId = method.id
        actionError = null
        dispatchKeySubmit(method.id)
    }

    BackHandler(enabled = handlesBack) { requestBack() }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(if (provider?.configured == true) R.string.provider_editor_edit_title else R.string.providers_add),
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
                actions = {
                    TopBarLoadingSlot(loading)
                },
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
                    onClick = {
                        if (!canSave) return@Button
                        saving = true
                        actionError = null
                        scope.launch {
                            when (val result = model.save(draftConnected, useAsDefault)) {
                                is Result.Success -> onSaved()
                                is Result.Failure -> {
                                    actionError = result.error
                                    saving = false
                                }
                            }
                        }
                    },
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
                provider?.let { Text(it.name, style = MaterialTheme.typography.headlineMedium) }
                if (methods.size > 1) {
                    Column(Modifier.fillMaxWidth().selectableGroup()) {
                        methods.sortedBy { it.id != "oauth" }.forEach { option ->
                            val selected = option.id == method?.id
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected, enabled = canChooseMethod, role = Role.RadioButton, onClick = {
                                        if (canChooseMethod && option.id != method?.id) {
                                            selectedMethodId = option.id
                                            keyAnswer = ""
                                            actionError = null
                                        }
                                    }),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null, enabled = canChooseMethod)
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
                method?.let { currentMethod ->
                    Column(Modifier.fillMaxWidth().animateContentSize()) {
                        if (currentMethod.interactive) {
                            if (activeOrPreparedPrompt != null) {
                                ProviderAuthPrompt(
                                    prompt = activeOrPreparedPrompt,
                                    answer = keyAnswer,
                                    onEdit = { keyAnswer = it },
                                    onSubmit = ::submitKey,
                                    onChoose = { optionId -> chooseKeyOption(currentMethod.id, optionId) },
                                    label = stringResource(if (activeOrPreparedPrompt is AuthPrompt.Input && activeOrPreparedPrompt.kind == AuthInputKind.Secret) R.string.common_api_key else R.string.provider_auth_response_label),
                                )
                            }
                            if (activeOrPreparedPrompt !is AuthPrompt.Select) {
                                AppOutlinedButton(
                                    onClick = {
                                        if (currentMethod.id == "api_key") submitKey()
                                        else {
                                            selectedMethodId = currentMethod.id
                                            actionError = null
                                            onAuthenticate(ProviderRoute.Authentication(destination.provider, currentMethod.id, state.draftId))
                                        }
                                    },
                                    enabled = canConnect,
                                    modifier = if (activeOrPreparedPrompt != null) Modifier.padding(top = 24.dp) else Modifier,
                                ) { LoadingButtonContent(visiblePrompt == ProviderKeyPrompt.Waiting) { Text(stringResource(R.string.provider_editor_connect)) } }
                            }
                        } else {
                            Text(currentMethod.name, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    val status = if (draftConnected) stringResource(R.string.common_connected) else currentMethod.status
                    if (status.isNotBlank()) Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Surface(
                        modifier = Modifier.toggleable(
                            value = useAsDefault,
                            enabled = selectable,
                            role = Role.Switch,
                            onValueChange = {
                                if (selectable) {
                                    selectedAsDefault = it
                                    actionError = null
                                }
                            },
                        ),
                        shape = RoundedCornerShape(24.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(R.string.provider_editor_default_toggle), Modifier.weight(1f))
                            Switch(checked = useAsDefault, onCheckedChange = null, enabled = selectable)
                        }
                    }
                    Text(
                        stringResource(
                            when {
                                currentDefault -> R.string.provider_editor_default_current
                                firstProvider -> R.string.provider_editor_default_first
                                else -> R.string.provider_editor_default_hint
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val visibleError = actionError ?: (state as? ProviderEditorUiState.Unavailable)?.error
                    ?: ready?.error ?: ready?.keyLoadError.takeIf { apiKeySelected }
                visibleError?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
        }
    }
    if (showDiscardDialog) AlertDialog(
        onDismissRequest = { showDiscardDialog = false },
        title = { Text(stringResource(R.string.common_discard_changes_title)) },
        text = { Text(stringResource(R.string.common_discard_changes_message)) },
        dismissButton = { AppOutlinedButton(onClick = { showDiscardDialog = false }) { Text(stringResource(R.string.common_keep_editing)) } },
        confirmButton = { AppOutlinedButton(onClick = ::performDiscard) { Text(stringResource(R.string.common_discard)) } },
    )
}
