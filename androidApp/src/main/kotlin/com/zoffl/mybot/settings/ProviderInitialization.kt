package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

suspend fun initializeProviderState(providers: ProviderSessions, state: AppStateService) {
    val session = providers.open().getOrElse { state.initializeProviders(Result.Failure(it)); return }
    try {
        val catalog = session.load()
        currentCoroutineContext().ensureActive()
        state.initializeProviders(catalog)
    } finally { session.close() }
}
