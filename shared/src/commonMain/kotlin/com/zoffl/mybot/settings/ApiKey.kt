package com.zoffl.mybot.settings

fun validApiKey(value: String): Boolean = value.isNotBlank() &&
    !value.startsWith("!") && '$' !in value && value.none { it.isWhitespace() || it.isISOControl() }
