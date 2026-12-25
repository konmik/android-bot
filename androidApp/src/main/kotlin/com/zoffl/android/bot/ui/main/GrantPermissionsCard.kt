package com.zoffl.android.bot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.SetupCard

@Composable
fun GrantPermissionsCard(onGrant: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    SetupCard(
        title = stringResource(R.string.setup_permissions_title),
        description = stringResource(R.string.setup_permissions_description),
        detail = stringResource(R.string.setup_permissions_detail),
        actionLabel = stringResource(R.string.setup_permissions_action),
        onAction = onGrant,
        modifier = modifier,
        enabled = enabled,
    )
}
