package com.zoffl.mybot.ui.settings.providers

import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import com.zoffl.mybot.ui.components.LoadingLayer


import org.koin.compose.viewmodel.koinViewModel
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
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.ProviderRoute

class ProviderDialogViewModel(session: ProviderModelsClient) : ViewModel() {
    val state = session.state
}

@Composable
fun ProviderDialogs(destination: ProviderRoute, onNavigate: (ProviderRoute) -> Unit,
    model: ProviderDialogViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val catalog = when (val source = state) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val error = when (val source = state) {
        is Readiness.Partial -> source.state.error
        is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> null
    }
    val provider = when (destination) {
        is ProviderRoute.ProviderMethods -> catalog?.providers?.firstOrNull { it.id == destination.provider }
        is ProviderRoute.Setup -> catalog?.providers?.firstOrNull { it.id == destination.provider }
        else -> null
    }
    val method = (destination as? ProviderRoute.Setup)?.let { route -> provider?.methods?.firstOrNull { it.id == route.method } }
    ProviderDialog(
        loading = state == Readiness.Loading,
        title = { Text(when (destination) {
            is ProviderRoute.AuthMethods -> "Select authentication method:"
            is ProviderRoute.ProviderMethods -> provider?.let { "Select authentication method for ${it.name}:" } ?: "Provider settings"
            is ProviderRoute.Setup -> provider?.let { "${it.name} setup" } ?: "Provider settings"
            else -> "Provider settings"
        }) },
        text = {
            if (catalog == null) error?.let { Text(it) }
            else when (destination) {
                is ProviderRoute.AuthMethods -> Column {
                    if (catalog.providers.any { option -> option.methods.any { it.id == "oauth" } }) {
                        ProviderChoice("Sign in with an account") { onNavigate(ProviderRoute.Selection("oauth")) }
                    }
                    if (catalog.providers.any { option -> option.methods.any { it.id == "api_key" } }) {
                        ProviderChoice("Sign in with an API key") { onNavigate(ProviderRoute.Selection("api_key")) }
                    }
                }
                is ProviderRoute.ProviderMethods -> {
                    if (provider == null) Text("This provider is no longer available.")
                    else Column {
                        provider.methods.forEach { option ->
                            ProviderChoice(option.name, option.status) {
                                onNavigate(if (option.interactive) ProviderRoute.Authentication(provider.id, option.id)
                                    else ProviderRoute.Setup(provider.id, option.id))
                            }
                        }
                    }
                }
                is ProviderRoute.Setup -> {
                    if (provider == null || method == null) Text("This provider setup is no longer available.")
                    else Column { Text(method.name); Text(method.status) }
                }
                else -> Unit
            }
        },
        confirmButton = { TextButton(onClick = { dispatcher.onBackPressed() }) {
            Text(if (destination is ProviderRoute.Setup) "Close" else "Cancel")
        } },
    )
}

@Composable
private fun ProviderDialog(loading: Boolean, title: @Composable () -> Unit, text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ProvideTextStyle(MaterialTheme.typography.headlineSmall, title)
            Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                LoadingLayer(loading, Modifier.matchParentSize(), backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { confirmButton() }
        }
    }
}
