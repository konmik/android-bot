package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collectLatest
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.ProviderSession
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState

fun providerFixtureState(catalog: ProviderCatalog): ProviderState {
    val model = catalog.authenticatedDefaultModel
    return if (model == null) Readiness.Partial(ProviderSetupState(catalog = catalog))
        else Readiness.Ready(ProviderSessionState(catalog, catalog.displayModels.first { it.ref == model }))
}

fun interface TestProviderLogin {
    suspend operator fun invoke(provider: String, method: String): Result<ProviderCatalog, String>
}

class FakeProviderSession : ProviderSession {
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
    var loginAction = TestProviderLogin { _, _ -> awaitCancellation() }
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
    override suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> = coroutineScope {
        val observation = launch(start = CoroutineStart.UNDISPATCHED) {
            auth.collectLatest { current ->
                interaction.onStateChanged(current)
                current.prompt?.let { prompt -> responses.add(prompt.id to interaction.requestAnswer(prompt)) }
            }
        }
        try { loginAction(provider, method).map { state.value = providerFixtureState(it) } }
        finally { observation.cancel() }
    }
}
