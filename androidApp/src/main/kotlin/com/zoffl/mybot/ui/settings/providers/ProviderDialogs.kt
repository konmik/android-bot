package com.zoffl.mybot.ui.settings.providers

import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingPill
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.ProviderChoice
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import org.koin.compose.viewmodel.koinViewModel

sealed interface ProviderDialogUiState {
    data class Loading(val title: UiText, @StringRes val closeLabelRes: Int) : ProviderDialogUiState
    data class ChooseMethod(
        val title: UiText,
        val providerId: String,
        val methods: List<ProviderMethod>,
        @StringRes val closeLabelRes: Int = R.string.common_cancel,
    ) : ProviderDialogUiState
    data class SetupInfo(
        val title: UiText,
        val methodName: String,
        val methodStatus: String,
        @StringRes val closeLabelRes: Int = R.string.common_close,
    ) : ProviderDialogUiState
    data class Unavailable(
        val title: UiText,
        val message: UiText?,
        @StringRes val closeLabelRes: Int,
    ) : ProviderDialogUiState
}

val ProviderDialogUiState.title: UiText
    get() = when (this) {
        is ProviderDialogUiState.Loading -> title
        is ProviderDialogUiState.ChooseMethod -> title
        is ProviderDialogUiState.SetupInfo -> title
        is ProviderDialogUiState.Unavailable -> title
    }

@get:StringRes
val ProviderDialogUiState.closeLabelRes: Int
    get() = when (this) {
        is ProviderDialogUiState.Loading -> closeLabelRes
        is ProviderDialogUiState.ChooseMethod -> closeLabelRes
        is ProviderDialogUiState.SetupInfo -> closeLabelRes
        is ProviderDialogUiState.Unavailable -> closeLabelRes
    }

private fun partialProviderError(source: ProviderState): UiText? =
    if (source is Readiness.Partial) source.state.error?.takeIf { it != UiText.Literal("") } else null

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

private fun buildChooseMethodState(provider: ModelProvider?, @StringRes closeLabelRes: Int): ProviderDialogUiState =
    if (provider == null) {
        ProviderDialogUiState.Unavailable(
            UiText.Resource(R.string.providers_dialog_settings_title),
            UiText.Resource(R.string.providers_dialog_unavailable),
            closeLabelRes,
        )
    } else {
        ProviderDialogUiState.ChooseMethod(
            UiText.Resource(R.string.providers_dialog_choose_method, listOf(provider.name)),
            provider.id,
            provider.methods,
        )
    }

private fun buildSetupInfoState(
    provider: ModelProvider?,
    methodId: String?,
    @StringRes closeLabelRes: Int,
): ProviderDialogUiState {
    if (provider == null) {
        return ProviderDialogUiState.Unavailable(
            UiText.Resource(R.string.providers_dialog_settings_title),
            UiText.Resource(R.string.providers_dialog_setup_unavailable),
            closeLabelRes,
        )
    }
    val title = UiText.Resource(R.string.providers_dialog_setup_title, listOf(provider.name))
    val method = findDialogMethod(provider, methodId)
        ?: return ProviderDialogUiState.Unavailable(title, UiText.Resource(R.string.providers_dialog_setup_unavailable), closeLabelRes)
    return ProviderDialogUiState.SetupInfo(title, method.name, method.status)
}

private fun resolveCatalogDialog(
    catalog: ProviderCatalog,
    providerId: String?,
    methodId: String?,
    isSetup: Boolean,
    @StringRes closeLabelRes: Int,
): ProviderDialogUiState {
    val provider = findDialogProvider(catalog, providerId)
    return if (isSetup) {
        buildSetupInfoState(provider, methodId, closeLabelRes)
    } else {
        buildChooseMethodState(provider, closeLabelRes)
    }
}

private fun buildDialogState(
    providerId: String?,
    methodId: String?,
    isSetup: Boolean,
    source: ProviderState,
): ProviderDialogUiState {
    val closeLabelRes = if (isSetup) R.string.common_close else R.string.common_cancel
    val settingsTitle = UiText.Resource(R.string.providers_dialog_settings_title)
    if (source == Readiness.Loading) return ProviderDialogUiState.Loading(settingsTitle, closeLabelRes)
    val catalog = source.catalog()
        ?: return ProviderDialogUiState.Unavailable(settingsTitle, partialProviderError(source), closeLabelRes)
    return resolveCatalogDialog(catalog, providerId, methodId, isSetup, closeLabelRes)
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
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) { Text(state.title.asString(), Modifier.weight(1f)) }
                LoadingPill(state is ProviderDialogUiState.Loading, testTag = "loading-layer")
            }
            Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    when (val current = state) {
                        is ProviderDialogUiState.Loading -> Unit
                        is ProviderDialogUiState.Unavailable -> current.message?.let { Text(it.asString()) }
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
                AppOutlinedButton(onClick = { dispatcher.onBackPressed() }) { Text(stringResource(state.closeLabelRes)) }
            }
        }
    }
}
