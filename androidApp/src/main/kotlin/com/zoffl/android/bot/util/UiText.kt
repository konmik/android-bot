package com.zoffl.android.bot.util

import android.content.Context
import androidx.annotation.StringRes

sealed interface UiText {
    data class Resource(@StringRes val resId: Int, val args: List<String> = emptyList()) : UiText
    data class Literal(val value: String) : UiText
}

fun UiText.resolve(context: Context): String = when (this) {
    is UiText.Literal -> value
    is UiText.Resource -> if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args.toTypedArray())
}
