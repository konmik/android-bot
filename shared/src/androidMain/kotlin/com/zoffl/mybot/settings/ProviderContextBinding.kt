package com.zoffl.mybot.settings

import kotlinx.coroutines.CompletableDeferred

class ProviderContextBinding {
    @Volatile private var source = CompletableDeferred<suspend () -> ProviderContext>()

    @Synchronized
    fun bind(context: suspend () -> ProviderContext) {
        if (!source.complete(context)) source = CompletableDeferred(context)
    }

    @Synchronized
    fun disconnect() {
        val error = IllegalStateException("The project session is unavailable.")
        source.completeExceptionally(error)
        source = CompletableDeferred<suspend () -> ProviderContext>().also { it.completeExceptionally(error) }
    }

    suspend fun current(): ProviderContext = source.await().invoke()
}
