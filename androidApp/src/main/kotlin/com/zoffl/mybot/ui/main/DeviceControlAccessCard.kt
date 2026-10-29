package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard
import com.zoffl.mybot.BuildConfig

@Composable
internal fun DeviceControlAccessCard(onSetUp: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Let ${BuildConfig.APP_NAME} control your phone",
        description = "Pair with Android debugging to let ${BuildConfig.APP_NAME} tap, type, and open apps for you.",
        detail = "Device control stays on this phone",
        actionLabel = "Set up device control",
        onAction = onSetUp,
        modifier = modifier,
    )
}
