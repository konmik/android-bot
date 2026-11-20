package com.zoffl.mybot.ui.settings.providers

import com.zoffl.mybot.ui.settings.SettingsDestination

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.ProviderRoute

@Composable
fun ProvidersScreen(
    onDefaultModel: () -> Unit,
    onNavigate: (ProviderRoute) -> Unit,
    model: ProvidersViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val catalog = when (val source = state) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val refreshing = catalog?.refreshing == true
    val enabled = !refreshing
    val error = when (val source = state) {
        is Readiness.Partial -> source.state.error
        is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> null
    }
    SettingsPage(SettingsDestination.Providers(), loading = state == Readiness.Loading) {
        if (catalog == null) {
            error?.let { Text(it) }
            if (error != null) TextButton(onClick = model::retry) { Text("Retry") }
            return@SettingsPage
        }
        val modelName: (ModelRef) -> String = { ref -> catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId }
        val providerName: (ModelRef) -> String = { ref -> catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider }
        Box(Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(Modifier.clickable(enabled = enabled, onClick = onDefaultModel)) {
                    SettingsCategory("Default model") {
                        val model = catalog.defaultModel
                        SettingsRow(model?.let(modelName) ?: "No default model", model?.let(providerName).orEmpty())
                    }
                }
                SettingsCategory("Providers") {
                    val configured = catalog.providers.filter { it.configured }
                    if (configured.isEmpty()) SettingsRow("No configured providers")
                    configured.forEach { provider ->
                        SettingsRow(provider.name, provider.status.orEmpty(), enabled = enabled && provider.methods.isNotEmpty()) {
                            val method = provider.methods.singleOrNull()
                            onNavigate(when {
                                method == null -> ProviderRoute.ProviderMethods(provider.id)
                                method.interactive -> ProviderRoute.Authentication(provider.id, method.id)
                                else -> ProviderRoute.Setup(provider.id, method.id)
                            })
                        }
                    }
                    SettingsRow("Add provider", "Use an account or API key", enabled = enabled) { onNavigate(ProviderRoute.AuthMethods()) }
                }
            }
            ContentReloadProgress(refreshing)
        }
        catalog.selectionError?.let {
            Text(it, modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error)
        }
    }
}
