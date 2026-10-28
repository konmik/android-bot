package com.zoffl.mybot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class ProviderCatalogViewModel(private val service: AppStateService) : ViewModel() {
    private var providerLoadJob: Job? = null

    suspend fun updateCatalog(action: suspend () -> ProviderCatalog): ProviderCatalog {
        val updated = action()
        currentCoroutineContext().ensureActive()
        service.showCatalog(updated)
        return updated
    }

    fun loadProviders(load: suspend () -> ProviderCatalog) {
        if (service.state.value.modelReadiness != ModelReadiness.Loading) {
            providerLoadJob?.cancel()
            return
        }
        if (providerLoadJob?.isActive == true) return
        providerLoadJob = viewModelScope.launch { loadProviderCatalog(load) }
    }

    private suspend fun loadProviderCatalog(load: suspend () -> ProviderCatalog) {
        if (service.state.value.modelReadiness != ModelReadiness.Loading) return
        try {
            val loaded = load()
            currentCoroutineContext().ensureActive()
            if (service.state.value.modelReadiness == ModelReadiness.Loading) service.publishCatalog(loaded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (service.state.value.modelReadiness == ModelReadiness.Loading) {
                service.update { it.copy(notice = error.message ?: "Could not load provider settings.") }
            }
        }
    }

}
