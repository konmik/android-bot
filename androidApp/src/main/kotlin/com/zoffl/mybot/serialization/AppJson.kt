package com.zoffl.mybot.serialization

import kotlinx.serialization.json.Json

internal val appJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    allowTrailingComma = true
    allowComments = true
    encodeDefaults = true
}
