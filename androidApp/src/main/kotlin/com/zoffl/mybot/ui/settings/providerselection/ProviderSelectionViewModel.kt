package com.zoffl.mybot.ui.settings.providerselection

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class ProviderSelectionUiState(
    val method: String, val search: String = "", val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val error: String? = null,
)

class ProviderSelectionViewModel(sessions: ProviderSessions, private val method: String) : ViewModel() {
    private val opened = sessions.open()
    private val session = (opened as? Result.Success)?.value
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(method, error = (opened as? Result.Failure)?.error))
    val state = mutableState.asStateFlow()
    private var job: Job? = null
    private var generation = 0L

    init {
        viewModelScope.launch {
            session?.catalog?.collect { catalog -> if (catalog != null) mutableState.value = state.value.copy(catalog = catalog) }
        }
        viewModelScope.launch {
            session?.failure?.collect { error -> mutableState.value = state.value.copy(error = error) }
        }
    }

    fun resume() {
        val expected = ++generation
        job?.cancel()
        session?.cancelRequests()
        mutableState.value = state.value.copy(loading = true, error = null)
        job = viewModelScope.launch {
            try { val result = (session ?: run { mutableState.value = state.value.copy(error = (opened as? Result.Failure)?.error); return@launch }).query(query())
                currentCoroutineContext().ensureActive()
                val loaded = result.getOrElse { if (generation == expected) mutableState.value = state.value.copy(error = it); return@launch }
                if (generation == expected) mutableState.value = state.value.copy(catalog = loaded) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == expected) mutableState.value = state.value.copy(error = error.message ?: "Could not load providers.") }
            finally { if (generation == expected) mutableState.value = state.value.copy(loading = false) }
        }
    }

    fun pause() { generation++; mutableState.value = state.value.copy(loading = false); job?.cancel(); job = null; session?.cancelRequests() }
    fun editSearch(value: String) {
        if (value == state.value.search) return
        mutableState.value = state.value.copy(search = value)
        resume()
    }
    fun query() = ProviderQuery(providerSearch = state.value.search, method = method)
    fun providers(catalog: ProviderCatalog) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { provider -> provider.methods.any { it.id == method } }

    override fun onCleared() { session?.close() }
}
