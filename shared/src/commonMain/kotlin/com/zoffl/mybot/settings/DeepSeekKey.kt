package com.zoffl.mybot.settings

fun validDeepSeekKey(value: String): Boolean = value.isNotBlank() &&
    !value.startsWith("!") && '$' !in value && value.none { it.isWhitespace() || it.isISOControl() }
