package com.zoffl.mybot.ui.settings.providers

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.ui.AppStateService

data class ProvidersUiState(val catalog: ProviderCatalog? = null, val loading: Boolean = false, val error: String? = null)

class ProvidersViewModel(sessions: ProviderSessions, private val service: AppStateService) : ViewModel() {
    private val opened = sessions.open()
    private val session = (opened as? Result.Success)?.value
    private val mutableState = MutableStateFlow(ProvidersUiState(error = (opened as? Result.Failure)?.error))
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var generation = 0L

    init {
        viewModelScope.launch {
            session?.catalog?.collect { catalog -> if (catalog != null) publish(catalog) }
        }
        viewModelScope.launch {
            session?.failure?.collect { error -> mutableState.value = state.value.copy(error = error) }
        }
    }

    fun resume() {
        val expected = ++generation
        job?.cancel()
        mutableState.value = state.value.copy(loading = true, error = null)
        job = viewModelScope.launch {
            try {
                val result = (session ?: run { mutableState.value = state.value.copy(error = (opened as? Result.Failure)?.error); return@launch }).load()
                currentCoroutineContext().ensureActive()
                val loaded = result.getOrElse { if (generation == expected) mutableState.value = state.value.copy(error = it); return@launch }
                if (generation == expected) publish(loaded)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == expected) mutableState.value = state.value.copy(error = error.message ?: "Could not load provider settings.") }
            finally { if (generation == expected) mutableState.value = state.value.copy(loading = false) }
        }
    }

    private fun publish(catalog: ProviderCatalog) {
        mutableState.value = state.value.copy(catalog = catalog)
        service.initializeProviders(Result.Success(catalog))
    }

    fun pause() { generation++; mutableState.value = state.value.copy(loading = false); job?.cancel(); job = null; session?.cancelRequests() }
    override fun onCleared() { session?.close() }
}
