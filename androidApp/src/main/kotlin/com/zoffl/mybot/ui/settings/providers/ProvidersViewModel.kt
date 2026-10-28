package com.zoffl.mybot.ui.settings.providers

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

internal data class ProvidersUiState(val catalog: ProviderCatalog? = null, val loading: Boolean = false, val error: String? = null)

internal class ProvidersViewModel(sessions: ProviderSessions) : ViewModel() {
    private val session = sessions.open()
    private val mutableState = MutableStateFlow(ProvidersUiState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var generation = 0L

    init {
        viewModelScope.launch {
            session.catalog.collect { catalog -> if (catalog != null) mutableState.value = state.value.copy(catalog = catalog) }
        }
        viewModelScope.launch {
            session.failure.collect { error -> mutableState.value = state.value.copy(error = error) }
        }
    }

    fun resume() {
        val expected = ++generation
        job?.cancel()
        mutableState.value = state.value.copy(loading = true, error = null)
        job = viewModelScope.launch {
            try { val loaded = session.load(); currentCoroutineContext().ensureActive(); if (generation == expected) mutableState.value = state.value.copy(catalog = loaded) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == expected) mutableState.value = state.value.copy(error = error.message ?: "Could not load provider settings.") }
            finally { if (generation == expected) mutableState.value = state.value.copy(loading = false) }
        }
    }

    fun pause() { generation++; mutableState.value = state.value.copy(loading = false); job?.cancel(); job = null; session.cancelRequests() }
    override fun onCleared() { session.close() }
}
