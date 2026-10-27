package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal class ProviderAuthenticationViewModel(private val service: AppStateService) : ViewModel() {
    private class Attempt(val request: ProviderRoute.Authentication, val job: Job)

    private var observation: Job? = null
    private var active: Attempt? = null
    private var cancelAuth: () -> Unit = {}
    private lateinit var loginProvider: ProviderLogin

    fun start(login: ProviderLogin, cancel: () -> Unit, scope: CoroutineScope = viewModelScope) {
        cancelAuth = cancel
        loginProvider = login
        if (observation != null) return
        observation = scope.launch {
            service.state.map { it.settings.providerRoute as? ProviderRoute.Authentication }
                .distinctUntilChanged().collect { request ->
                    if (active?.request != request) {
                        cancelAttempt()
                        if (request != null) {
                            lateinit var attempt: Attempt
                            val job = scope.launch(start = CoroutineStart.LAZY) { authenticate(attempt) }
                            attempt = Attempt(request, job)
                            active = attempt
                            job.start()
                        }
                    }
                }
        }
    }

    private suspend fun authenticate(attempt: Attempt) {
        val request = attempt.request
        try {
            val catalog = loginProvider(request.provider, request.method)
            currentCoroutineContext().ensureActive()
            if (active === attempt && service.state.value.settings.providerRoute == request) {
                active = null
                service.showCatalog(catalog)
                service.update { it.copy(settings = it.settings.copy(providerRoute = null)) }
            }
        } catch (cancelled: CancellationException) {
            if (active === attempt) cancelAttempt()
            throw cancelled
        } catch (error: Exception) {
            if (active === attempt && service.state.value.settings.providerRoute == request) {
                active = null
                service.update { it.copy(settings = it.settings.copy(providerError = error.message, providerRoute = null)) }
            }
        } finally {
            if (active === attempt) active = null
        }
    }

    private fun cancelAttempt() {
        val attempt = active ?: return
        active = null
        attempt.job.cancel()
        cancelAuth()
    }

    fun leave() {
        observation?.cancel()
        observation = null
        cancelAttempt()
    }

    override fun onCleared() = leave()
}
