package com.zoffl.mybot.ui.settings.providers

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject

@Composable
internal fun ProviderDialogs(onNavigate: (ProviderRoute?) -> Unit, onLogin: ProviderLoginRequest,
    service: AppStateService = koinInject(), model: ProvidersViewModel = viewModel { ProvidersViewModel(service) }) {
    val state by model.state.collectAsState()
    val catalog = state.settingsCatalog ?: return
    val route = state.settings.providerRoute
    val enabled = state.settings.enabled
    val loading = state.settings.phase == com.zoffl.mybot.ui.settings.SettingsPhase.Loading ||
        state.settings.phase == com.zoffl.mybot.ui.settings.SettingsPhase.SavingProvider
    when (route) {
        is ProviderRoute.AuthMethods -> ProviderDialog(
            title = { Text("Select authentication method:") },
            text = {
                Column {
                    if (catalog.providers.any { provider -> provider.methods.any { it.id == "oauth" } }) {
                        ProviderChoice("Sign in with an account", enabled = enabled && !loading) { onNavigate(ProviderRoute.Selection("oauth")) }
                    }
                    if (catalog.providers.any { provider -> provider.methods.any { it.id == "api_key" } }) {
                        ProviderChoice("Sign in with an API key", enabled = enabled && !loading) { onNavigate(ProviderRoute.Selection("api_key")) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { onNavigate(null) }) { Text("Cancel") } },
        )
        is ProviderRoute.ProviderMethods -> catalog.providers.firstOrNull { it.id == route.provider }?.let { provider ->
            ProviderDialog(
                title = { Text("Select authentication method for ${provider.name}:") },
                text = {
                    Column {
                        provider.methods.forEach { method ->
                            ProviderChoice(method.name, method.status, enabled && !loading) { onLogin(provider.id, method.id, null) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { onNavigate(null) }) { Text("Cancel") } },
            )
        }
        is ProviderRoute.Setup -> {
            val provider = catalog.providers.first { it.id == route.provider }
            val method = provider.methods.first { it.id == route.method }
            ProviderDialog(
                title = { Text("${provider.name} setup") },
                text = { Column { Text(method.name); Text(method.status) } },
                confirmButton = { TextButton(onClick = { onNavigate(route.returnTo) }) { Text("Close") } },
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
