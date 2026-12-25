package com.zoffl.android.bot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.SetupCard

@Composable
fun SearchSetupCard(onSettings: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = stringResource(R.string.setup_search_title),
        description = stringResource(R.string.setup_search_description),
        detail = stringResource(R.string.setup_search_detail),
        actionLabel = stringResource(R.string.setup_search_action),
        onAction = onSettings,
        modifier = modifier,
    )
}
