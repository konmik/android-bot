package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard

@Composable
internal fun ModelSetupCard(onSetUp: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    SetupCard(
        title = "Choose a model to start chatting",
        description = "Sign in to a provider and choose your default model in Settings.",
        detail = "Chat becomes available when your model is ready.",
        actionLabel = "Set up model",
        onAction = onSetUp,
        modifier = modifier,
        enabled = enabled,
    )
}
