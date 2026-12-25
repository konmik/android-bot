package com.zoffl.android.bot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.SetupCard

@Composable
fun ModelSetupCard(onSetUp: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    SetupCard(
        title = stringResource(R.string.setup_model_title),
        description = stringResource(R.string.setup_model_description),
        detail = stringResource(R.string.setup_model_detail),
        actionLabel = stringResource(R.string.setup_model_action),
        onAction = onSetUp,
        modifier = modifier,
        enabled = enabled,
    )
}
