package com.zoffl.android.bot.ui.settings.providers

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.stateful.settings.setupError
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingPill
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.components.ProviderChoice
import com.zoffl.android.bot.ui.viewModelArguments
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

data class ProviderMethodChoice(
    val name: String,
    val status: String,
    val destination: ProviderRoute,
)

sealed interface ProviderMethodsUiState {
    data object Loading : ProviderMethodsUiState
    data class Ready(
        val title: UiText,
        val choices: List<ProviderMethodChoice>,
    ) : ProviderMethodsUiState
    data class Unavailable(
        val title: UiText,
        val message: UiText?,
    ) : ProviderMethodsUiState
}

sealed interface ProviderSetupUiState {
    data object Loading : ProviderSetupUiState
    data class Ready(
        val title: UiText,
        val methodName: String,
        val methodStatus: String,
    ) : ProviderSetupUiState
    data class Unavailable(
        val title: UiText,
        val message: UiText?,
    ) : ProviderSetupUiState
}

private fun findDialogProvider(catalog: ProviderCatalog, providerId: String): ModelProvider? =
    catalog.providers.firstOrNull { it.id == providerId }

private fun findDialogMethod(provider: ModelProvider, methodId: String): ProviderMethod? =
    provider.methods.firstOrNull { it.id == methodId }

private fun projectProviderMethodsState(providerId: String, source: ProviderState): ProviderMethodsUiState {
    val settingsTitle = UiText.Resource(R.string.providers_dialog_settings_title)
    if (source == Readiness.Loading) return ProviderMethodsUiState.Loading
    val catalog = source.catalog()
        ?: return ProviderMethodsUiState.Unavailable(settingsTitle, source.setupError())
    val provider = findDialogProvider(catalog, providerId)
        ?: return ProviderMethodsUiState.Unavailable(
            settingsTitle,
            UiText.Resource(R.string.providers_dialog_unavailable),
        )
    return ProviderMethodsUiState.Ready(
        title = UiText.Resource(R.string.providers_dialog_choose_method, listOf(provider.name)),
        choices = provider.methods.map { option ->
            ProviderMethodChoice(
                name = option.name,
                status = option.status,
                destination = providerMethodDestination(provider.id, option),
            )
        },
    )
}

private fun projectProviderSetupState(
    providerId: String,
    methodId: String,
    source: ProviderState,
): ProviderSetupUiState {
    val settingsTitle = UiText.Resource(R.string.providers_dialog_settings_title)
    if (source == Readiness.Loading) return ProviderSetupUiState.Loading
    val catalog = source.catalog()
        ?: return ProviderSetupUiState.Unavailable(settingsTitle, source.setupError())
    val provider = findDialogProvider(catalog, providerId)
        ?: return ProviderSetupUiState.Unavailable(
            settingsTitle,
            UiText.Resource(R.string.providers_dialog_setup_unavailable),
        )
    val title = UiText.Resource(R.string.providers_dialog_setup_title, listOf(provider.name))
    val method = findDialogMethod(provider, methodId)
        ?: return ProviderSetupUiState.Unavailable(
            title,
            UiText.Resource(R.string.providers_dialog_setup_unavailable),
        )
    return ProviderSetupUiState.Ready(title, method.name, method.status)
}

class ProviderMethodsViewModel(
    private val session: ProviderModelsClient,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val stateful: Stateful<ProviderMethodsUiState> = stateful(
        scope = viewModelScope,
        initial = projectProviderMethodsState(providerId, session.state.value),
        reduce = { projectProviderMethodsState(providerId, it) },
        combined = session.state,
    )
    val state: StateFlow<ProviderMethodsUiState> = stateful.state

    init {
        viewModelScope.launch {
            captureResult({ it.message ?: "Could not load provider methods." }) {
                session.load()
            }.flatMap { it }.handleFailure { }
        }
    }
}

class ProviderSetupViewModel(
    private val session: ProviderModelsClient,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val methodId = savedState.get<String>("method")!!
    private val stateful: Stateful<ProviderSetupUiState> = stateful(
        scope = viewModelScope,
        initial = projectProviderSetupState(providerId, methodId, session.state.value),
        reduce = { projectProviderSetupState(providerId, methodId, it) },
        combined = session.state,
    )
    val state: StateFlow<ProviderSetupUiState> = stateful.state

    init {
        viewModelScope.launch {
            captureResult({ it.message ?: "Could not load provider setup." }) {
                session.load()
            }.flatMap { it }.handleFailure { }
        }
    }
}

@Composable
fun ProviderMethodsDialog(
    destination: ProviderRoute.ProviderMethods,
    onNavigate: (ProviderRoute) -> Unit,
    onDismiss: () -> Unit,
    model: ProviderMethodsViewModel = koinViewModel(
        key = "provider-methods:${destination.provider}",
        extras = viewModelArguments { putString("provider", destination.provider) },
    ),
) {
    val state by model.state.collectAsState()
    val title = when (val current = state) {
        ProviderMethodsUiState.Loading -> UiText.Resource(R.string.providers_dialog_settings_title)
        is ProviderMethodsUiState.Ready -> current.title
        is ProviderMethodsUiState.Unavailable -> current.title
    }
    ProviderDialogShell(
        title = title,
        loading = state is ProviderMethodsUiState.Loading,
        closeLabelRes = R.string.common_cancel,
        onDismiss = onDismiss,
    ) {
        when (val current = state) {
            ProviderMethodsUiState.Loading -> Unit
            is ProviderMethodsUiState.Unavailable -> current.message?.let { Text(it.asString()) }
            is ProviderMethodsUiState.Ready -> Column {
                current.choices.forEach { option ->
                    ProviderChoice(option.name, option.status) { onNavigate(option.destination) }
                }
            }
        }
    }
}

@Composable
fun ProviderSetupDialog(
    destination: ProviderRoute.Setup,
    onDismiss: () -> Unit,
    model: ProviderSetupViewModel = koinViewModel(
        key = "provider-setup:${destination.provider}:${destination.method}",
        extras = viewModelArguments {
            putString("provider", destination.provider)
            putString("method", destination.method)
        },
    ),
) {
    val state by model.state.collectAsState()
    val title = when (val current = state) {
        ProviderSetupUiState.Loading -> UiText.Resource(R.string.providers_dialog_settings_title)
        is ProviderSetupUiState.Ready -> current.title
        is ProviderSetupUiState.Unavailable -> current.title
    }
    ProviderDialogShell(
        title = title,
        loading = state is ProviderSetupUiState.Loading,
        closeLabelRes = R.string.common_close,
        onDismiss = onDismiss,
    ) {
        when (val current = state) {
            ProviderSetupUiState.Loading -> Unit
            is ProviderSetupUiState.Unavailable -> current.message?.let { Text(it.asString()) }
            is ProviderSetupUiState.Ready -> Column {
                Text(current.methodName)
                Text(current.methodStatus)
            }
        }
    }
}

@Composable
private fun ProviderDialogShell(
    title: UiText,
    loading: Boolean,
    @StringRes closeLabelRes: Int,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) { Text(title.asString(), Modifier.weight(1f)) }
                LoadingPill(loading, testTag = "loading-layer")
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    content()
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppOutlinedButton(onClick = onDismiss) { Text(stringResource(closeLabelRes)) }
            }
        }
    }
}
