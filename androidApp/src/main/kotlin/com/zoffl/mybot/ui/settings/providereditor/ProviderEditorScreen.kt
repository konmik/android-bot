package com.zoffl.mybot.ui.settings.providereditor

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderAuthPrompt
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Result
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
    var actionError by remember { mutableStateOf<String?>(null) }

    val methods = state.provider?.methods.orEmpty()
    val method = methods.firstOrNull { it.id == selectedMethodId } ?: if (state.draftConnected) null else {
        methods.firstOrNull { it.configured } ?: methods.firstOrNull { it.id == "oauth" } ?: methods.firstOrNull()
    }
    val apiKeySelected = method?.id == "api_key"
    val visiblePrompt = state.keyPrompt.takeIf { apiKeySelected && !state.draftConnected } ?: ProviderKeyPrompt.Idle
    val activeOrPreparedPrompt = when (visiblePrompt) {
        is ProviderKeyPrompt.Prepared -> visiblePrompt.prompt
        is ProviderKeyPrompt.Active -> visiblePrompt.prompt
        ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting -> null
    }
    val promptKey = when (visiblePrompt) {
        is ProviderKeyPrompt.Prepared -> "prepared:${visiblePrompt.prompt.id}"
        is ProviderKeyPrompt.Active -> "active:${visiblePrompt.prompt.id}"
        ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting -> null
    }
    var keyAnswer by remember(promptKey, method?.id) { mutableStateOf("") }

    val leaving = saving || discarding
    val busy = state.loading || leaving
    val connecting = visiblePrompt == ProviderKeyPrompt.Waiting || visiblePrompt is ProviderKeyPrompt.Active
    val requiredDefault = state.firstProvider || state.currentDefault
    val useAsDefault = requiredDefault || selectedAsDefault
    val selectable = !busy && !requiredDefault
    val canChooseMethod = !busy && !state.draftConnected && !connecting
    val hasChanges = state.draftConnected || keyAnswer.isNotEmpty() || (!requiredDefault && selectedAsDefault)
    val handlesBack = leaving || hasChanges || connecting
    val canConnect = !busy && method?.interactive == true && !state.draftConnected &&
        visiblePrompt != ProviderKeyPrompt.Waiting &&
        (activeOrPreparedPrompt == null || (activeOrPreparedPrompt.type != "select" &&
            (activeOrPreparedPrompt.type != "secret" || keyAnswer.isNotBlank())))
    val canSave = !busy && method?.let {
        (it.interactive && state.draftConnected) || it.configured && when (visiblePrompt) {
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
            when (val result = model.discard()) {
                is Result.Success -> onBack()
                is Result.Failure -> {
                    actionError = result.error
                    discarding = false
                }
            }
        }
    }

    fun requestBack() {
        if (leaving) return
        if (hasChanges) showDiscardDialog = true else performDiscard()
    }

    fun submitKey() {
        if (!canConnect) return
        selectedMethodId = method.id
        actionError = null
        when (visiblePrompt) {
            is ProviderKeyPrompt.Prepared -> {
                val prepared = PreparedAuthAnswer(visiblePrompt.prompt, keyAnswer)
                scope.launch { model.connectApiKey(prepared) }
            }
            is ProviderKeyPrompt.Active -> {
                model.respond(visiblePrompt.prompt.id, keyAnswer)
            }
            ProviderKeyPrompt.Idle -> {
                scope.launch { model.connectApiKey() }
            }
            ProviderKeyPrompt.Waiting -> Unit
        }
    }

    BackHandler(enabled = handlesBack) { requestBack() }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                title = { Text("Add provider", fontSize = 22.sp) },
                navigationIcon = {
                    IconButton(onClick = ::requestBack, enabled = !leaving) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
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
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = ::requestBack,
                    enabled = !leaving,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text("Cancel") }
                Button(
                    onClick = {
                        if (!canSave) return@Button
                        saving = true
                        actionError = null
                        scope.launch {
                            when (val result = model.save(useAsDefault)) {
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
                ) { Text("Save") }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                state.provider?.let { Text(it.name, style = MaterialTheme.typography.headlineMedium) }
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
                                        "oauth" -> "Sign in with an account"
                                        "api_key" -> "Sign in with an API key"
                                        else -> option.name
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
                method?.let { currentMethod ->
                    Column(Modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        if (currentMethod.interactive) {
                            if (activeOrPreparedPrompt != null) {
                                ProviderAuthPrompt(
                                    prompt = activeOrPreparedPrompt,
                                    answer = keyAnswer,
                                    onEdit = { keyAnswer = it },
                                    onSubmit = ::submitKey,
                                    onChoose = { promptId, optionId ->
                                        selectedMethodId = currentMethod.id
                                        when (visiblePrompt) {
                                            is ProviderKeyPrompt.Prepared -> scope.launch {
                                                model.connectApiKey(PreparedAuthAnswer(activeOrPreparedPrompt, optionId))
                                            }
                                            is ProviderKeyPrompt.Active -> model.choose(promptId, optionId)
                                            ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting -> Unit
                                        }
                                    },
                                    label = if (activeOrPreparedPrompt.type == "secret") "API key" else "Response",
                                )
                            }
                            ContentReloadProgress(visiblePrompt == ProviderKeyPrompt.Waiting)
                            if (activeOrPreparedPrompt?.type != "select") {
                                OutlinedButton(
                                    onClick = {
                                        if (currentMethod.id == "api_key") submitKey()
                                        else {
                                            selectedMethodId = currentMethod.id
                                            actionError = null
                                            onAuthenticate(ProviderRoute.Authentication(destination.provider, currentMethod.id, state.draftId))
                                        }
                                    },
                                    enabled = canConnect,
                                ) { Text("Connect") }
                            }
                        } else {
                            Text(currentMethod.name, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    val status = if (state.draftConnected) "Connected" else currentMethod.status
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
                            Text("Select as default provider", Modifier.weight(1f))
                            Switch(checked = useAsDefault, onCheckedChange = null, enabled = selectable)
                        }
                    }
                    Text(
                        when {
                            state.currentDefault -> "This is your default provider. Select another provider to replace it."
                            state.firstProvider -> "Your first provider will be selected as the default."
                            else -> "When selected, a model from this provider will be used by default."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val visibleError = actionError ?: state.error ?: state.keyLoadError.takeIf { apiKeySelected }
                visibleError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            LoadingLayer(leaving || (state.loading && state.provider == null), Modifier.matchParentSize())
            ContentReloadProgress(state.loading && state.provider != null, Modifier.padding(horizontal = 24.dp))
        }
    }
    if (showDiscardDialog) AlertDialog(
        onDismissRequest = { showDiscardDialog = false },
        title = { Text("Discard changes?") },
        text = { Text("Your changes have not been saved.") },
        dismissButton = { TextButton(onClick = { showDiscardDialog = false }) { Text("Keep editing") } },
        confirmButton = { TextButton(onClick = ::performDiscard) { Text("Discard") } },
    )
}
