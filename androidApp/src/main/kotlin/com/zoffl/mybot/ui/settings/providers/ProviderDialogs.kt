package com.zoffl.mybot.ui.settings.providers

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingPill
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderChoice
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import org.koin.compose.viewmodel.koinViewModel

sealed interface ProviderDialogUiState {
    data class Loading(val title: String, val closeLabel: String) : ProviderDialogUiState
    data class ChooseMethod(
        val title: String,
        val providerId: String,
        val methods: List<ProviderMethod>,
        val closeLabel: String = "Cancel",
    ) : ProviderDialogUiState
    data class SetupInfo(
        val title: String,
        val methodName: String,
        val methodStatus: String,
        val closeLabel: String = "Close",
    ) : ProviderDialogUiState
    data class Unavailable(
        val title: String,
        val message: String,
        val closeLabel: String,
    ) : ProviderDialogUiState
}

val ProviderDialogUiState.title: String
    get() = when (this) {
        is ProviderDialogUiState.Loading -> title
        is ProviderDialogUiState.ChooseMethod -> title
        is ProviderDialogUiState.SetupInfo -> title
        is ProviderDialogUiState.Unavailable -> title
    }

val ProviderDialogUiState.closeLabel: String
    get() = when (this) {
        is ProviderDialogUiState.Loading -> closeLabel
        is ProviderDialogUiState.ChooseMethod -> closeLabel
        is ProviderDialogUiState.SetupInfo -> closeLabel
        is ProviderDialogUiState.Unavailable -> closeLabel
    }

private fun nonNullError(error: String?): String = error ?: ""

private fun partialProviderError(source: ProviderState): String =
    if (source is Readiness.Partial) nonNullError(source.state.error) else ""

private fun findDialogProvider(catalog: ProviderCatalog, providerId: String?): ModelProvider? {
    if (providerId == null) return null
    for (provider in catalog.providers) {
        if (provider.id == providerId) return provider
    }
    return null
}

private fun findDialogMethod(provider: ModelProvider, methodId: String?): ProviderMethod? {
    if (methodId == null) return null
    for (method in provider.methods) {
        if (method.id == methodId) return method
    }
    return null
}

private fun buildChooseMethodState(provider: ModelProvider?, closeLabel: String): ProviderDialogUiState =
    if (provider == null) {
        ProviderDialogUiState.Unavailable("Provider settings", "This provider is no longer available.", closeLabel)
    } else {
        ProviderDialogUiState.ChooseMethod("Select authentication method for ${provider.name}:", provider.id, provider.methods)
    }

private fun buildSetupInfoState(
    provider: ModelProvider?,
    methodId: String?,
    closeLabel: String,
): ProviderDialogUiState {
    if (provider == null) {
        return ProviderDialogUiState.Unavailable("Provider settings", "This provider setup is no longer available.", closeLabel)
    }
    val title = "${provider.name} setup"
    val method = findDialogMethod(provider, methodId)
        ?: return ProviderDialogUiState.Unavailable(title, "This provider setup is no longer available.", closeLabel)
    return ProviderDialogUiState.SetupInfo(title, method.name, method.status)
}

private fun resolveCatalogDialog(
    catalog: ProviderCatalog,
    providerId: String?,
    methodId: String?,
    isSetup: Boolean,
    closeLabel: String,
): ProviderDialogUiState {
    val provider = findDialogProvider(catalog, providerId)
    return if (isSetup) {
        buildSetupInfoState(provider, methodId, closeLabel)
    } else {
        buildChooseMethodState(provider, closeLabel)
    }
}

private fun buildDialogState(
    providerId: String?,
    methodId: String?,
    isSetup: Boolean,
    source: ProviderState,
): ProviderDialogUiState {
    val closeLabel = if (isSetup) "Close" else "Cancel"
    if (source == Readiness.Loading) return ProviderDialogUiState.Loading("Provider settings", closeLabel)
    val catalog = source.catalog()
        ?: return ProviderDialogUiState.Unavailable("Provider settings", partialProviderError(source), closeLabel)
    return resolveCatalogDialog(catalog, providerId, methodId, isSetup, closeLabel)
}

class ProviderDialogViewModel(session: ProviderModelsClient, savedState: SavedStateHandle) : ViewModel() {
    private val providerId = savedState.get<String>("provider")
    private val methodId = savedState.get<String>("method")
    private val isSetup = savedState.get<Boolean>("is-setup") == true

    private val stateful: Stateful<ProviderDialogUiState> = stateful(
        scope = viewModelScope,
        initial = buildDialogState(providerId, methodId, isSetup, session.state.value),
        reduce = { buildDialogState(providerId, methodId, isSetup, it) },
        combined = session.state,
    )
    val state: StateFlow<ProviderDialogUiState> = stateful.state
}

@Composable
fun ProviderDialogs(
    destination: ProviderRoute,
    onNavigate: (ProviderRoute) -> Unit,
    model: ProviderDialogViewModel = koinViewModel(
        key = "provider-dialog:$destination",
        extras = viewModelArguments {
            when (destination) {
                is ProviderRoute.ProviderMethods -> {
                    putString("provider", destination.provider)
                    putBoolean("is-setup", false)
                }
                is ProviderRoute.Setup -> {
                    putString("provider", destination.provider)
                    putString("method", destination.method)
                    putBoolean("is-setup", true)
                }
                else -> Unit
            }
        },
    ),
) {
    val state by model.state.collectAsState()
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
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
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) { Text(state.title, Modifier.weight(1f)) }
                LoadingPill(state is ProviderDialogUiState.Loading, label = "Loading", testTag = "loading-layer")
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    when (val current = state) {
                        is ProviderDialogUiState.Loading -> Unit
                        is ProviderDialogUiState.Unavailable -> if (current.message.isNotEmpty()) Text(current.message)
                        is ProviderDialogUiState.ChooseMethod -> Column {
                            current.methods.forEach { option ->
                                ProviderChoice(option.name, option.status) {
                                    onNavigate(
                                        if (option.interactive) ProviderRoute.Authentication(current.providerId, option.id)
                                        else ProviderRoute.Setup(current.providerId, option.id)
                                    )
                                }
                            }
                        }
                        is ProviderDialogUiState.SetupInfo -> Column {
                            Text(current.methodName)
                            Text(current.methodStatus)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppOutlinedButton(onClick = { dispatcher.onBackPressed() }) { Text(state.closeLabel) }
            }
        }
    }
}
