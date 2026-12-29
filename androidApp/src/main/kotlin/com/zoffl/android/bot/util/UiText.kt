package com.zoffl.android.bot.util

import androidx.annotation.StringRes

sealed interface UiText {
    data class Resource(@StringRes val resId: Int, val args: List<String> = emptyList()) : UiText
    data class Literal(val value: String) : UiText
}
