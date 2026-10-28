package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard

@Composable
internal fun DeviceControlAccessCard(appName: String, onSetUp: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Let $appName control your phone",
        description = "Pair with Android debugging to let $appName tap, type, and open apps for you.",
        detail = "Device control stays on this phone",
        actionLabel = "Set up device control",
        onAction = onSetUp,
        modifier = modifier,
    )
}
