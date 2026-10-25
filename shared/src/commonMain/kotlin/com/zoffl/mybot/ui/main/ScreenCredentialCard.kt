package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard

@Composable
internal fun ScreenCredentialCard(onSettings: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Screen unlock required",
        description = "Save your phone's PIN or password to unlock the screen for device control.",
        detail = "Stored encrypted on this phone",
        actionLabel = "Set up screen unlock",
        onAction = onSettings,
        modifier = modifier,
    )
}
