package com.zoffl.mybot.gateway.settings

import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.minutes

class ProviderIdleTimeout {
    suspend fun await() = delay(15.minutes)
}
