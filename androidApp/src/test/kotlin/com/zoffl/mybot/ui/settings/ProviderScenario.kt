package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery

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
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel

fun providerFixtureState(catalog: ProviderCatalog): ProviderState {
    val model = catalog.availableDefaultModel()
    return if (model == null) Readiness.Partial(ProviderSetupState(catalog = catalog))
        else Readiness.Ready(ProviderSessionState(catalog, model))
}

class ProviderScenario {
    val auth = MutableStateFlow(ProviderAuthState())
    val state = MutableStateFlow<ProviderState>(Readiness.Loading)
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

    val mock = mockk<ProviderModelsClient> {
        every { this@mockk.state } returns this@ProviderScenario.state
        coEvery { load() } coAnswers {
            when (val source = this@ProviderScenario.state.value) {
                is Readiness.Ready -> return@coAnswers Result.Success(Unit)
                is Readiness.Partial -> if (source.state.catalog != null) return@coAnswers Result.Success(Unit)
                Readiness.Loading, Readiness.NotSetUp -> Unit
            }
            loadAction().map { this@ProviderScenario.state.value = providerFixtureState(it) }
        }
        coEvery { query(any()) } coAnswers {
            val query = firstArg<ProviderQuery>()
            queries.add(query)
            queryAction(query)
        }
        coEvery { refresh() } coAnswers { refreshAction().map { this@ProviderScenario.state.value = providerFixtureState(it) } }
        coEvery { setDefault(any()) } coAnswers { saveAction(firstArg()).map { this@ProviderScenario.state.value = providerFixtureState(it) } }
        coEvery { signIn(any(), any(), any()) } coAnswers {
            val provider = firstArg<String>()
            val method = secondArg<String>()
            val interaction = thirdArg<AuthenticationInteraction>()
            coroutineScope {
                val observation = launch(start = CoroutineStart.UNDISPATCHED) {
                    auth.collectLatest { current ->
                        interaction.onStateChanged(current)
                        current.prompt?.let { prompt ->
                            responses.add(prompt.id to interaction.requestAnswer(prompt))
                        }
                    }
                }
                try {
                    loginAction(provider, method).map { this@ProviderScenario.state.value = providerFixtureState(it) }
                } finally {
                    observation.cancel()
                }
            }
        }
    }
}
