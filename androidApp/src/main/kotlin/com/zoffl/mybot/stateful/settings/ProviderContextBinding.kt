package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import kotlinx.coroutines.CompletableDeferred
import com.zoffl.mybot.gateway.settings.ProviderContext

class ProviderContextBinding {
    @Volatile private var source = CompletableDeferred<Result<suspend () -> Result<ProviderContext, String>, String>>()

    @Synchronized
    fun bind(context: suspend () -> Result<ProviderContext, String>) {
        val value = Result.Success(context)
        if (!source.complete(value)) source = CompletableDeferred(value)
    }

    @Synchronized
    fun disconnect() {
        val failure = Result.Failure("The project session is unavailable.")
        source.complete(failure)
        source = CompletableDeferred(failure)
    }

    suspend fun current(): Result<ProviderContext, String> = source.await().getOrElse { return Result.Failure(it) }.invoke()
}
