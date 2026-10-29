package com.zoffl.mybot.settings

import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun initializeProviderState(providers: ProviderSessions, state: AppStateService) {
    val session = providers.open()
    try {
        val catalog = session.load()
        currentCoroutineContext().ensureActive()
        state.initializeProviders(Result.success(catalog))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        state.initializeProviders(Result.failure(error))
    } finally { session.close() }
}
