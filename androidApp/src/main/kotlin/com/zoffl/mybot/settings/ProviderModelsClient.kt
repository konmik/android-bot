package com.zoffl.mybot.settings

import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import com.zoffl.mybot.serialization.appJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

class ProviderModelsClient(
    private val catalogs: ProviderCatalogRepository,
    private val worker: ProviderWorker,
    private val commands: ProviderCatalogCommands,
    private val initialLoad: ProviderInitialLoad,
    ioDispatcher: CoroutineDispatcher,
) : ProviderSession, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    override val state = combine(catalogs.state, worker.state, initialLoad.state, ::project)
        .stateIn(scope, SharingStarted.Eagerly, Readiness.Loading)

    private fun project(data: ProviderCatalogData, worker: ProviderWorkerState, load: Loadable<Result<Unit, String>>): ProviderState {
        if (worker.connection == ProviderConnectionStatus.Closed) return Readiness.NotSetUp
        val catalog = data.catalog
        val failure = ((load as? Loadable.State)?.value as? Result.Failure)?.error
        val error = failure?.takeIf { it.isNotBlank() } ?: failure?.let { "Could not load provider settings." }
        val busy = worker.busy || catalog?.refreshing == true
        val defaultModel = catalog?.authenticatedDefaultModel
        return when {
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(catalog, catalog.displayModels.first { it.ref == defaultModel }, busy))
            catalog != null || error != null -> Readiness.Partial(ProviderSetupState(catalog, error.takeIf { catalog == null }, busy))
            else -> Readiness.Loading
        }
    }

    private suspend fun awaitPublished() {
        state.first { it == project(catalogs.state.value, worker.state.value, initialLoad.state.value) }
    }

    override suspend fun load(): Result<Unit, String> = initialLoad.load().also { awaitPublished() }
    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> =
        commands.request("query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) }, query = query)
    override suspend fun refresh(): Result<Unit, String> = commands.request("refresh_catalog").map { Unit }.also { awaitPublished() }
    override suspend fun setDefault(model: ModelRef): Result<Unit, String> =
        commands.request("set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) }).map { Unit }.also { awaitPublished() }

    fun setUiVisible(visible: Boolean) = worker.setUiVisible(visible)

    override fun close() {
        initialLoad.close()
        worker.close()
        scope.launch { state.first { it == Readiness.NotSetUp }; scope.cancel() }
    }
}
