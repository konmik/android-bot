package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderGatewayReply
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private sealed interface CatalogLoad {
    data object Idle : CatalogLoad
    class Loading(val completion: CompletableDeferred<Result<Unit, String>>) : CatalogLoad
    data object Loaded : CatalogLoad
    data class Failed(val error: String) : CatalogLoad
    data object Closed : CatalogLoad
}

private data class CatalogLocalState(
    val load: CatalogLoad = CatalogLoad.Idle,
    val gatewayWorking: Boolean = false,
    val available: Boolean = true,
    val localOperations: Int = 0,
    val sequence: Long = 0L,
)

class ProviderModelsClient(
    private val catalogs: ProviderCatalogRepository,
    private val gateway: ProviderGateway,
    private val commands: ProviderCatalogCommands,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val localState = MutableStateFlow(CatalogLocalState())
    val state = combine(catalogs.state, localState, ::project)
        .stateIn(scope, SharingStarted.Eagerly, project(catalogs.state.value, localState.value))

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { event ->
                when (event) {
                    is ProviderGatewayEvent.Connected -> {
                        catalogs.setActiveSource(event.sourceId)
                        localState.update { it.copy(sequence = maxOf(it.sequence, event.sequence)) }
                    }
                    is ProviderGatewayEvent.Catalog -> {
                        catalogs.publish(event.value)
                        localState.update { it.copy(sequence = maxOf(it.sequence, event.sequence)) }
                    }
                    is ProviderGatewayEvent.CatalogReply -> {
                        catalogs.publishReply(event.sourceId, event.value)
                        localState.update { it.copy(sequence = maxOf(it.sequence, event.sequence)) }
                    }
                    is ProviderGatewayEvent.Disconnected -> {
                        catalogs.markDisconnected(event.message)
                        localState.update { it.copy(sequence = maxOf(it.sequence, event.sequence)) }
                    }
                    is ProviderGatewayEvent.Work -> {
                        localState.update {
                            it.copy(gatewayWorking = event.working, available = event.available, sequence = maxOf(it.sequence, event.sequence))
                        }
                    }
                    is ProviderGatewayEvent.LoginStarted -> {
                        localState.update { it.copy(sequence = maxOf(it.sequence, event.sequence)) }
                    }
                    is ProviderGatewayEvent.Authentication -> {
                        localState.update { it.copy(sequence = maxOf(it.sequence, event.sequence)) }
                    }
                }
            }
        }
    }

    private fun project(data: ProviderCatalogData, local: CatalogLocalState): ProviderState {
        if (!local.available || local.load == CatalogLoad.Closed) return Readiness.NotSetUp
        val catalog = data.catalog
        val failure = (local.load as? CatalogLoad.Failed)?.error
        val error = failure?.takeIf { it.isNotBlank() } ?: failure?.let { "Could not load provider settings." }
        val busy = local.gatewayWorking || local.localOperations > 0 || catalog?.refreshing == true
        val defaultModel = catalog?.availableDefaultModel()
        return when {
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(catalog, defaultModel, busy))
            catalog != null || error != null -> Readiness.Partial(ProviderSetupState(catalog, error.takeIf { catalog == null }, busy))
            else -> Readiness.Loading
        }
    }

    private suspend fun awaitPublished() {
        val target = gateway.eventSequence()
        if (target > 0L) localState.first { it.sequence >= target || !it.available || it.load == CatalogLoad.Closed }
        state.first { it == project(catalogs.state.value, localState.value) }
    }

    private suspend fun execute(action: suspend () -> Result<ProviderGatewayReply, String>): Result<Unit, String> =
        action().map { }.also { awaitPublished() }

    private suspend fun loadCatalog(): Result<Unit, String> {
        while (true) {
            val current = localState.value
            if (current.load == CatalogLoad.Closed || !scope.isActive || !current.available) return Result.Failure("Provider settings are closed.")
            if (catalogs.state.value.catalog != null) return Result.Success(Unit)
            if (current.load is CatalogLoad.Loading) return current.load.completion.await()
            val pending = CatalogLoad.Loading(CompletableDeferred(scope.coroutineContext[Job]))
            if (!localState.compareAndSet(current, current.copy(load = pending))) {
                pending.completion.cancel()
                continue
            }
            scope.launch {
                try {
                    val reply = if (catalogs.state.value.catalog != null) Result.Success(null)
                    else captureResult({ it.message ?: "Could not load provider settings." }) { commands.getCatalog() }.flatMap { it }
                    val result = reply.map { }
                    val target = gateway.eventSequence()
                    if (target > 0L) localState.first { it.sequence >= target || !it.available || it.load == CatalogLoad.Closed }
                    val next = when (result) {
                        is Result.Success -> CatalogLoad.Loaded
                        is Result.Failure -> CatalogLoad.Failed(result.error)
                    }
                    localState.update { state -> if (state.load === pending) state.copy(load = next) else state }
                    pending.completion.complete(result)
                } catch (cancelled: CancellationException) {
                    localState.update { state -> if (state.load === pending) state.copy(load = CatalogLoad.Idle) else state }
                    pending.completion.cancel(cancelled)
                    throw cancelled
                }
            }
            return pending.completion.await()
        }
    }

    suspend fun load(): Result<Unit, String> = loadCatalog().also { awaitPublished() }
    suspend fun saveProvider(draftId: String): Result<Unit, String> = execute { commands.saveProvider(draftId) }
    suspend fun discardProvider(draftId: String): Result<Unit, String> = execute { commands.discardProvider(draftId) }
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> {
        localState.update { it.copy(localOperations = it.localOperations + 1) }
        return try {
            commands.query(query)
        } finally {
            localState.update { it.copy(localOperations = it.localOperations - 1) }
        }
    }
    suspend fun refresh(): Result<Unit, String> = execute { commands.refresh() }
    suspend fun setDefault(model: ModelRef): Result<Unit, String> = execute { commands.setDefault(model) }
    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = execute { commands.setModelEffort(model, level) }

    suspend fun selectProviderDefault(provider: String): Result<Unit, String> {
        val source = state.first { source ->
            when (source) {
                is Readiness.Ready -> !source.state.catalog.refreshing
                is Readiness.Partial -> source.state.catalog?.refreshing != true
                Readiness.NotSetUp -> true
                Readiness.Loading -> false
            }
        }
        val catalog = when (source) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> source.state.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        } ?: return Result.Failure("Could not load provider settings.")
        if (catalog.availableDefaultModel()?.provider == provider) return Result.Success(Unit)
        val choices = query(ProviderQuery(scope = "all")).getOrElse { return Result.Failure(it) }
        val model = choices.models.firstOrNull { it.provider == provider }
            ?: return Result.Failure(choices.refreshError ?: "This provider has no available models supporting images.")
        return setDefault(model.ref)
    }

    fun close() {
        val previous = localState.getAndUpdate { it.copy(load = CatalogLoad.Closed) }.load
        if (previous == CatalogLoad.Closed) return
        if (previous is CatalogLoad.Loading) previous.completion.cancel()
        gateway.close()
        scope.launch { state.first { it == Readiness.NotSetUp }; scope.cancel() }
    }
}
