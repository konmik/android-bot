package com.zoffl.android.bot.ui.settings

import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.availableDefaultModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.map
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
            is Readiness.Ready -> Result.Success(source.state.catalog.copy(refreshing = false))
            is Readiness.Partial -> Result.Success(((source.state as? ProviderSetupState.NeedsDefault)?.catalog ?: ProviderCatalog()).copy(refreshing = false))
            Readiness.Loading, Readiness.NotSetUp -> Result.Success(ProviderCatalog())
        }
    }
    val queries = mutableListOf<ProviderQuery>()
    val responses = mutableListOf<String>()
    var activeSessionToken: String? = null

    val authentication = mockk<ProviderAuthentication> {
        every { this@mockk.state } returns auth
        coEvery { signIn(any(), any(), any(), any(), any()) } coAnswers {
            val provider = firstArg<String>()
            val method = secondArg<String>()
            val token = arg<String>(4)
            activeSessionToken = token
            if (auth.value is ProviderAuthState.Idle) auth.value = ProviderAuthState.Active(sessionToken = token)
            try {
                loginAction(provider, method).map { this@ProviderScenario.state.value = providerFixtureState(it) }
            } finally {
                if (activeSessionToken == token) activeSessionToken = null
                auth.value = ProviderAuthState.Idle
            }
        }
        coEvery { previewPrompt(any(), any()) } returns Result.Success(null)
        every { respond(any(), any()) } answers {
            val answer = firstArg<String>()
            val token = secondArg<String?>()
            val current = auth.value as? ProviderAuthState.Active
            val activePrompt = current?.activePrompt
            if (current != null && (token == null || current.sessionToken == token) &&
                activePrompt != null && activePrompt.prompt is AuthPrompt.Input && !activePrompt.submitting
            ) {
                responses.add(answer)
                auth.value = current.copy(activePrompt = activePrompt.copy(submitting = true))
            }
            Result.Success(Unit)
        }
        every { choose(any(), any()) } answers {
            val optionId = firstArg<String>()
            val token = secondArg<String?>()
            val current = auth.value as? ProviderAuthState.Active
            val activePrompt = current?.activePrompt
            val prompt = activePrompt?.prompt as? AuthPrompt.Select
            if (current != null && (token == null || current.sessionToken == token) &&
                prompt != null && prompt.options.any { it.id == optionId } && !activePrompt.submitting
            ) {
                responses.add(optionId)
                auth.value = current.copy(activePrompt = activePrompt.copy(submitting = true))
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
        coEvery { refresh() } coAnswers {
            val previous = this@ProviderScenario.state.value
            val currentCatalog = when (previous) {
                is Readiness.Ready -> previous.state.catalog
                is Readiness.Partial -> (previous.state as? ProviderSetupState.NeedsDefault)?.catalog
                Readiness.Loading, Readiness.NotSetUp -> null
            }
            if (currentCatalog != null && !currentCatalog.refreshing) {
                this@ProviderScenario.state.value = providerFixtureState(currentCatalog.copy(refreshing = true))
            }
            var completed = false
            try {
                refreshAction().map {
                    completed = true
                    this@ProviderScenario.state.value = providerFixtureState(it)
                }
            } finally {
                if (!completed && currentCatalog != null) {
                    val now = this@ProviderScenario.state.value
                    val nowCatalog = when (now) {
                        is Readiness.Ready -> now.state.catalog
                        is Readiness.Partial -> (now.state as? ProviderSetupState.NeedsDefault)?.catalog
                        Readiness.Loading, Readiness.NotSetUp -> null
                    }
                    if (nowCatalog == currentCatalog.copy(refreshing = true)) {
                        this@ProviderScenario.state.value = providerFixtureState(currentCatalog)
                    }
                }
            }
        }
        coEvery { setDefault(any()) } coAnswers { saveAction(firstArg()).map { this@ProviderScenario.state.value = providerFixtureState(it) } }
    }
}
