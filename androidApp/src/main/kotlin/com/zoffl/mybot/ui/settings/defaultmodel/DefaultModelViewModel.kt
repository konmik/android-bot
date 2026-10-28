package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSessions
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class DefaultModelUiState(
    val search: String = "", val scope: String? = null, val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val saving: Boolean = false, val error: String? = null,
)

internal class DefaultModelViewModel(sessions: ProviderSessions, private val service: AppStateService) : ViewModel() {
    private val session = sessions.open()
    private val mutableState = MutableStateFlow(DefaultModelUiState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var generation = 0L
    private var refreshJob: Job? = null
    private var resumed = false

    init {
        viewModelScope.launch {
            session.failure.collect { error -> mutableState.value = state.value.copy(error = error) }
        }
        viewModelScope.launch {
            session.catalog.collect { catalog -> if (catalog != null) mutableState.value = state.value.copy(catalog = catalog) }
        }
    }

    fun resume() {
        resumed = true
        query(state.value.scope)
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try { session.refresh() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutableState.value = state.value.copy(error = error.message) }
        }
    }

    fun pause() {
        resumed = false
        generation++
        mutableState.value = state.value.copy(loading = false)
        job?.cancel(); refreshJob?.cancel(); session.cancelRefresh()
        if (!state.value.saving) session.cancelRequests()
        job = null; refreshJob = null
    }

    fun editSearch(value: String) {
        if (value == state.value.search) return
        mutableState.value = state.value.copy(search = value)
        query(state.value.scope)
    }

    fun query(scope: String?) {
        if (state.value.saving) {
            mutableState.value = state.value.copy(scope = scope)
            return
        }
        val expected = ++generation
        mutableState.value = state.value.copy(scope = scope, loading = true, error = null)
        job?.cancel()
        session.cancelRequests()
        job = viewModelScope.launch {
            try {
                val loaded = session.query(ProviderQuery(modelSearch = state.value.search, scope = scope))
                currentCoroutineContext().ensureActive()
                if (generation == expected) mutableState.value = state.value.copy(catalog = loaded, scope = loaded.scope)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == expected) mutableState.value = state.value.copy(error = error.message ?: "Could not load models.") }
            finally { if (generation == expected) mutableState.value = state.value.copy(loading = false) }
        }
    }

    fun select(model: ModelRef) {
        if (state.value.saving) return
        val search = state.value.search
        val scope = state.value.scope
        mutableState.value = state.value.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                val catalog = session.setDefault(model)
                currentCoroutineContext().ensureActive()
                service.publishCatalog(catalog)
                mutableState.value = state.value.copy(catalog = catalog)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutableState.value = state.value.copy(error = error.message ?: "Could not save the default model.") }
            finally {
                mutableState.value = state.value.copy(saving = false)
                if (resumed && (state.value.search != search || state.value.scope != scope)) query(state.value.scope)
            }
        }
    }

    override fun onCleared() { session.close() }
}
