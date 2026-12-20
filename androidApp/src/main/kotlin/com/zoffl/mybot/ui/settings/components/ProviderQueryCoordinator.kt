package com.zoffl.mybot.ui.settings.components

import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.canonicalCatalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

data class ProviderQueryState(
    val catalog: ProviderCatalog? = null,
    val error: String? = null,
    val query: ProviderQuery = ProviderQuery(),
    val querying: Boolean = false,
    val generation: Long = 0L,
)

class ProviderQueryCoordinator(
    private val session: ProviderModelsClient,
    private val fallbackError: String,
    private val scope: CoroutineScope,
) {
    private val jobLock = Any()
    private var activeJob: Job? = null

    private val mutableState = MutableStateFlow(ProviderQueryState())
    val state: StateFlow<ProviderQueryState> = mutableState.asStateFlow()

    init {
        scope.launch {
            session.state.map { it.canonicalCatalog() }.distinctUntilChanged().collect {
                val next = mutableState.updateAndGet { current ->
                    current.copy(generation = current.generation + 1L, querying = true)
                }
                launchQuery(next.query, next.generation)
            }
        }
    }

    fun request(query: ProviderQuery) {
        val previous = mutableState.getAndUpdate { current ->
            if (current.query == query) current
            else current.copy(query = query, generation = current.generation + 1L, querying = true)
        }
        if (previous.query == query) return
        launchQuery(query, previous.generation + 1L)
    }

    suspend fun run(query: ProviderQuery) {
        val next = mutableState.updateAndGet { current ->
            current.copy(query = query, generation = current.generation + 1L, querying = true)
        }
        cancelActiveJob()
        execute(next.query, next.generation)
    }

    fun recordError(message: String) {
        mutableState.update { it.copy(error = message) }
    }

    private fun cancelActiveJob() {
        val previous = synchronized(jobLock) {
            val existing = activeJob
            activeJob = null
            existing
        }
        previous?.cancel()
    }

    private fun launchQuery(query: ProviderQuery, requestGeneration: Long) {
        val job = scope.launch { execute(query, requestGeneration) }
        val replaced = synchronized(jobLock) {
            if (mutableState.value.generation == requestGeneration) {
                val existing = activeJob
                activeJob = job
                existing
            } else {
                job
            }
        }
        replaced?.cancel()
    }

    private suspend fun execute(query: ProviderQuery, requestGeneration: Long) {
        try {
            val result = captureResult({ it.message ?: fallbackError }) {
                session.query(query)
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            mutableState.update { current ->
                if (current.generation != requestGeneration) current
                else when (result) {
                    is Result.Success -> current.copy(
                        catalog = result.value,
                        error = null,
                        querying = false,
                    )
                    is Result.Failure -> current.copy(
                        error = result.error,
                        querying = false,
                    )
                }
            }
        } finally {
            mutableState.update { current ->
                if (current.generation == requestGeneration && current.querying) current.copy(querying = false) else current
            }
        }
    }
}
