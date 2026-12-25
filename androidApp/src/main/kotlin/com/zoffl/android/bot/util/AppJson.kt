package com.zoffl.android.bot.util

import kotlinx.serialization.json.Json

val appJson = Json {
    ignoreUnknownKeys = true
    allowTrailingComma = true
    allowComments = true
    encodeDefaults = true
}
