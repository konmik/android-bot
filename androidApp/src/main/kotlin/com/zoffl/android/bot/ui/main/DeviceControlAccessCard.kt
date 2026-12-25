package com.zoffl.android.bot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.SetupCard

@Composable
fun DeviceControlAccessCard(onSetUp: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = stringResource(R.string.setup_device_control_title, BuildConfig.APP_NAME),
        description = stringResource(R.string.setup_device_control_description, BuildConfig.APP_NAME),
        detail = stringResource(R.string.setup_device_control_detail),
        actionLabel = stringResource(R.string.setup_device_control_action),
        onAction = onSetUp,
        modifier = modifier,
    )
}
