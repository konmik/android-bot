package com.zoffl.mybot.ui.settings.providers

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow

@kotlinx.serialization.Serializable
sealed interface ProviderRoute : androidx.navigation3.runtime.NavKey {
    @kotlinx.serialization.Serializable
    data object AuthMethods : ProviderRoute
    @kotlinx.serialization.Serializable
    data class Selection(val method: String) : ProviderRoute
    @kotlinx.serialization.Serializable
    data class ProviderMethods(val provider: String) : ProviderRoute
    @kotlinx.serialization.Serializable
    data class Authentication(val provider: String, val method: String, val returnTo: ProviderRoute?) : ProviderRoute
    @kotlinx.serialization.Serializable
    data class Setup(val provider: String, val method: String, val returnTo: ProviderRoute?) : ProviderRoute
}

internal fun interface ProviderLoginRequest {
    operator fun invoke(provider: String, method: String, route: ProviderRoute?)
}

@Composable
internal fun ProvidersScreen(
    onRetry: () -> Unit,
    onDefaultModel: () -> Unit,
    onNavigate: (ProviderRoute?) -> Unit,
    onLogin: ProviderLoginRequest,
    onChooseProvider: (String) -> Unit,
    service: AppStateService = koinInject(),
    model: ProvidersViewModel = viewModel { ProvidersViewModel(service) },
) {
    val state by model.state.collectAsState()
    val catalog = state.settingsCatalog ?: return
    val loading = state.settings.phase == com.zoffl.mybot.ui.settings.SettingsPhase.Loading || state.settings.phase == com.zoffl.mybot.ui.settings.SettingsPhase.SavingProvider
    val error = state.providerFailure ?: state.settings.providerError
    val route = state.settings.providerRoute
    val enabled = state.settings.enabled
    val modelName: (ModelRef) -> String = { ref -> catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId }
    val providerName: (ModelRef) -> String = { ref -> catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider }
    Column(Modifier.clickable(enabled = enabled && !loading, onClick = onDefaultModel)) {
        SettingsCategory("Default model") {
            val model = catalog.defaultModel
            SettingsRow(model?.let(modelName) ?: "No default model", model?.let(providerName).orEmpty())
        }
    }
    SettingsCategory("Providers") {
        if (loading) SettingsRow("Loading provider settings...")
        val configured = catalog.providers.filter { it.configured }
        if (configured.isEmpty() && !loading) SettingsRow("No configured providers")
        configured.forEach { provider ->
            SettingsRow(provider.name, provider.status.orEmpty(), enabled = enabled && !loading && provider.methods.isNotEmpty()) {
                onChooseProvider(provider.id)
            }
        }
        SettingsRow("Add provider", "Use an account or API key", enabled = enabled && !loading) { onNavigate(ProviderRoute.AuthMethods) }
    }
    (error ?: catalog.selectionError)?.let {
        Text(it, modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error)
        TextButton(onClick = onRetry, enabled = enabled && !loading) { Text("Retry") }
    }
    when (route) {
        ProviderRoute.AuthMethods -> AlertDialog(
            onDismissRequest = { onNavigate(null) },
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
            AlertDialog(
                onDismissRequest = { onNavigate(null) },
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
            AlertDialog(
                onDismissRequest = { onNavigate(route.returnTo) },
                title = { Text("${provider.name} setup") },
                text = { Column { Text(method.name); Text(method.status) } },
                confirmButton = { TextButton(onClick = { onNavigate(route.returnTo) }) { Text("Close") } },
            )
        }
        else -> Unit
    }
}

@Composable
internal fun ProviderChoice(label: String, summary: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp), color = Color.Transparent) {
        Column(Modifier.heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 16.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}
