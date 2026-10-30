package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result

fun interface RetryProviders {
    suspend operator fun invoke(): Result<ProviderCatalog, String>
}
