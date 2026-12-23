package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow

fun providerFixtureState(catalog: ProviderCatalog): ProviderState {
    val model = catalog.availableDefaultModel()
    return if (model == null) Readiness.Partial(ProviderSetupState.NeedsDefault(catalog = catalog))
    else Readiness.Ready(ProviderSessionState(catalog, model))
}

class ProviderScenario {
    val auth = MutableStateFlow<ProviderAuthState>(ProviderAuthState.Idle)
    val state = MutableStateFlow<ProviderState>(Readiness.Loading)
    var loadAction: suspend () -> Result<ProviderCatalog, String> = { Result.Success(ProviderCatalog()) }
    var queryAction: suspend (ProviderQuery) -> Result<ProviderCatalog, String> = { query ->
        val catalog = when (val source = state.value) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> (source.state as? ProviderSetupState.NeedsDefault)?.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        }
        Result.Success(catalog?.copy(scope = query.scope ?: "scoped") ?: ProviderCatalog(scope = query.scope ?: "scoped"))
    }
    var loginAction: suspend (String, String) -> Result<ProviderCatalog, String> = { _, _ -> awaitCancellation() }
    var saveAction: suspend (ModelRef) -> Result<ProviderCatalog, String> = {
        when (val source = state.value) {
            is Readiness.Ready -> Result.Success(source.state.catalog)
            is Readiness.Partial -> Result.Success((source.state as? ProviderSetupState.NeedsDefault)?.catalog ?: ProviderCatalog())
            Readiness.Loading, Readiness.NotSetUp -> Result.Success(ProviderCatalog())
        }
    }
    var refreshAction: suspend () -> Result<ProviderCatalog, String> = {
        when (val source = state.value) {
            is Readiness.Ready -> Result.Success(source.state.catalog)
            is Readiness.Partial -> Result.Success((source.state as? ProviderSetupState.NeedsDefault)?.catalog ?: ProviderCatalog())
            Readiness.Loading, Readiness.NotSetUp -> Result.Success(ProviderCatalog())
        }
    }
    val queries = mutableListOf<ProviderQuery>()
    val responses = mutableListOf<String>()

    val authentication = mockk<ProviderAuthentication> {
        every { this@mockk.state } returns auth
        coEvery { signIn(any(), any(), any(), any()) } coAnswers {
            val provider = firstArg<String>()
            val method = secondArg<String>()
            if (auth.value is ProviderAuthState.Idle) auth.value = ProviderAuthState.Active()
            try {
                loginAction(provider, method).map { this@ProviderScenario.state.value = providerFixtureState(it) }
            } finally {
                auth.value = ProviderAuthState.Idle
            }
        }
        coEvery { previewPrompt(any(), any()) } returns Result.Success(null)
        every { respond(any()) } answers {
            val answer = firstArg<String>()
            val current = auth.value as? ProviderAuthState.Active
            if (current != null && current.prompt != null && !current.submitting) {
                responses.add(answer)
                auth.value = current.copy(submitting = true)
            }
            Result.Success(Unit)
        }
        every { choose(any()) } answers {
            val optionId = firstArg<String>()
            val current = auth.value as? ProviderAuthState.Active
            val prompt = current?.prompt
            if (current != null && prompt != null && prompt.type == "select" &&
                prompt.options.any { it.id == optionId } && !current.submitting
            ) {
                responses.add(optionId)
                auth.value = current.copy(submitting = true)
            }
            Result.Success(Unit)
        }
    }

    val mock = mockk<ProviderModelsClient> {
        every { this@mockk.state } returns this@ProviderScenario.state
        coEvery { load() } coAnswers {
            when (val source = this@ProviderScenario.state.value) {
                is Readiness.Ready -> return@coAnswers Result.Success(Unit)
                is Readiness.Partial -> if (source.state is ProviderSetupState.NeedsDefault) return@coAnswers Result.Success(Unit)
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
    }
}
