package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard

@Composable
fun ScreenCredentialCard(onSettings: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Screen unlock required",
        description = "Set up screen unlock for device control. Save your phone's PIN or password, or choose \"there is no PIN or password\".",
        detail = "If you save a PIN or password, it is encrypted on this phone.",
        actionLabel = "Set up screen unlock",
        onAction = onSettings,
        modifier = modifier,
    )
}
