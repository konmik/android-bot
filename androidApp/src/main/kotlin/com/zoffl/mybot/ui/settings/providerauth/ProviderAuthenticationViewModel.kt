package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal class ProviderAuthenticationViewModel(private val service: AppStateService) : ViewModel() {
    private var observation: Job? = null
    private var cancelAuth: () -> Unit = {}
    private lateinit var loginProvider: ProviderLogin

    fun start(login: ProviderLogin, cancel: () -> Unit, scope: CoroutineScope = viewModelScope) {
        cancelAuth = cancel
        loginProvider = login
        if (observation != null) return
        observation = scope.launch {
            service.state.map { it.settings.providerRoute as? ProviderRoute.Authentication }
                .distinctUntilChanged().collectLatest { request ->
                    if (request != null) try {
                        val catalog = loginProvider(request.provider, request.method)
                        if (service.state.value.settings.providerRoute == request) {
                            service.showCatalog(catalog)
                            service.update { it.copy(settings = it.settings.copy(providerRoute = null)) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (service.state.value.settings.providerRoute == request) service.update {
                            it.copy(settings = it.settings.copy(providerError = error.message, providerRoute = null))
                        }
                    } finally { cancelAuth() }
                }
        }
    }

    fun leave() {
        observation?.cancel()
        observation = null
        cancelAuth()
    }

    override fun onCleared() = leave()
}
