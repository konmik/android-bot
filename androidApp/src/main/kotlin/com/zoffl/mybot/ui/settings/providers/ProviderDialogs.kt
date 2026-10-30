package com.zoffl.mybot.ui.settings.providers


import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.zoffl.mybot.ui.settings.components.ProviderChoice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.ui.settings.ProviderRoute
import org.koin.compose.koinInject

data class ProviderDialogUiState(val catalog: ProviderCatalog? = null, val error: String? = null)

class ProviderDialogViewModel(service: AppStateService) : ViewModel() {
    val state = service.state.map { app -> ProviderDialogUiState(app.providerCatalog, app.providerFailure) }
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            ProviderDialogUiState(service.state.value.providerCatalog, service.state.value.providerFailure))
}

@Composable
fun ProviderDialogs(destination: ProviderRoute, onNavigate: (ProviderRoute) -> Unit,
    service: AppStateService = koinInject(),
    model: ProviderDialogViewModel = koinViewModel(parameters = { parametersOf(service) })) {
    val state by model.state.collectAsState()
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val catalog = state.catalog
    if (catalog == null) {
        ProviderDialog(title = { Text("Provider settings") },
            text = { Text(state.error ?: "Loading settings...") },
            confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }) { Text("Cancel") } })
        return
    }
    val route = destination
    val enabled = true
    when (route) {
        is ProviderRoute.AuthMethods -> ProviderDialog(
            title = { Text("Select authentication method:") },
            text = {
                Column {
                    if (catalog.providers.any { provider -> provider.methods.any { it.id == "oauth" } }) {
                        ProviderChoice("Sign in with an account", enabled = enabled) { onNavigate(ProviderRoute.Selection("oauth")) }
                    }
                    if (catalog.providers.any { provider -> provider.methods.any { it.id == "api_key" } }) {
                        ProviderChoice("Sign in with an API key", enabled = enabled) { onNavigate(ProviderRoute.Selection("api_key")) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }, enabled = enabled) { Text("Cancel") } },
        )
        is ProviderRoute.ProviderMethods -> {
            val provider = catalog.providers.firstOrNull { it.id == route.provider }
            if (provider == null) {
                ProviderDialog(title = { Text("Provider settings") }, text = { Text("This provider is no longer available.") },
                    confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }) { Text("Close") } })
                return
            }
            ProviderDialog(
                title = { Text("Select authentication method for ${provider.name}:") },
                text = {
                    Column {
                        provider.methods.forEach { method ->
                            ProviderChoice(method.name, method.status, enabled) { onNavigate(if (method.interactive) ProviderRoute.Authentication(provider.id, method.id) else ProviderRoute.Setup(provider.id, method.id)) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }, enabled = enabled) { Text("Cancel") } },
            )
        }
        is ProviderRoute.Setup -> {
            val provider = catalog.providers.firstOrNull { it.id == route.provider }
            val method = provider?.methods?.firstOrNull { it.id == route.method }
            if (provider == null || method == null) {
                ProviderDialog(title = { Text("Provider settings") }, text = { Text("This provider setup is no longer available.") },
                    confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }) { Text("Close") } })
                return
            }
            ProviderDialog(
                title = { Text("${provider.name} setup") },
                text = { Column { Text(method.name); Text(method.status) } },
                confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }, enabled = enabled) { Text("Close") } },
            )
        }
        else -> Unit
    }
}

@Composable
private fun ProviderDialog(title: @Composable () -> Unit, text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ProvideTextStyle(MaterialTheme.typography.headlineSmall, title)
            ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { confirmButton() }
        }
    }
}
