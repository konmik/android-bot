package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.settings.*
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

fun providerFixtureState(catalog: ProviderCatalog): ProviderState {
    val model = catalog.authenticatedDefaultModel
    return if (model == null) Readiness.Partial(ProviderSetupState(catalog = catalog))
        else Readiness.Ready(ProviderSessionState(catalog, catalog.displayModels.first { it.ref == model }))
}

class FakeProviderSession : ProviderSession, ProviderLoginFactory {
    val auth = MutableStateFlow(ProviderAuthState())
    override val state = MutableStateFlow<ProviderState>(Readiness.Loading)
    var loadAction: suspend () -> Result<ProviderCatalog, String> = { Result.Success(ProviderCatalog()) }
    var queryAction: suspend (ProviderQuery) -> Result<ProviderCatalog, String> = { query ->
        val catalog = when (val source = state.value) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> source.state.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        }
        Result.Success(catalog?.copy(scope = query.scope ?: "scoped") ?: ProviderCatalog(scope = query.scope ?: "scoped"))
    }
    var loginAction: suspend (String, String) -> Result<ProviderCatalog, String> = { _, _ -> awaitCancellation() }
    var saveAction: suspend (ModelRef) -> Result<ProviderCatalog, String> = {
        when (val source = state.value) {
            is Readiness.Ready -> Result.Success(source.state.catalog)
            is Readiness.Partial -> Result.Success(source.state.catalog ?: ProviderCatalog())
            Readiness.Loading, Readiness.NotSetUp -> Result.Success(ProviderCatalog())
        }
    }
    var refreshAction: suspend () -> Result<ProviderCatalog, String> = {
        when (val source = state.value) {
            is Readiness.Ready -> Result.Success(source.state.catalog)
            is Readiness.Partial -> Result.Success(source.state.catalog ?: ProviderCatalog())
            Readiness.Loading, Readiness.NotSetUp -> Result.Success(ProviderCatalog())
        }
    }
    val queries = mutableListOf<ProviderQuery>()
    val responses = mutableListOf<Pair<String, String>>()
    override suspend fun load(): Result<Unit, String> {
        when (val source = state.value) {
            is Readiness.Ready -> return Result.Success(Unit)
            is Readiness.Partial -> if (source.state.catalog != null) return Result.Success(Unit)
            Readiness.Loading, Readiness.NotSetUp -> Unit
        }
        return loadAction().map { state.value = providerFixtureState(it) }
    }
    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> { queries.add(query); return queryAction(query) }
    override suspend fun refresh() = refreshAction().map { state.value = providerFixtureState(it) }
    override suspend fun setDefault(model: ModelRef) = saveAction(model).map { state.value = providerFixtureState(it) }
    override fun create(provider: String, method: String): ProviderLogin = object : ProviderLogin {
        override val state = auth
        private var job: Job? = null
        override suspend fun run(): Result<Unit, String> {
            job = currentCoroutineContext()[Job]
            return loginAction(provider, method).map { this@FakeProviderSession.state.value = providerFixtureState(it) }
        }
        override fun respond(promptId: String, value: String): Result<Unit, String> { responses.add(promptId to value); return Result.Success(Unit) }
        override fun close() { job?.cancel() }
    }
}
