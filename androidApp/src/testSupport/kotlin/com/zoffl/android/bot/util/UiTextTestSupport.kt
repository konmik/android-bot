package com.zoffl.android.bot.util

import android.content.Context

fun UiText.resolve(context: Context): String = when (this) {
    is UiText.Literal -> value
    is UiText.Resource -> if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args.toTypedArray())
}
