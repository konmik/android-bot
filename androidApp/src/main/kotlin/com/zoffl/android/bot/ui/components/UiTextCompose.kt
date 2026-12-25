package com.zoffl.android.bot.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.zoffl.android.bot.util.UiText

@Composable
fun UiText.asString(): String = when (this) {
    is UiText.Literal -> value
    is UiText.Resource -> if (args.isEmpty()) stringResource(resId) else stringResource(resId, *args.toTypedArray())
}
