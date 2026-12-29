package com.zoffl.android.bot

import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.PreparedAuthAnswer
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.availableDefaultModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class ProviderScenario(private val dependencies: TestAppDependencies, private val scope: CoroutineScope) {
    val state = MutableStateFlow(dependencies.service.providers.value)
    val mock = mockk<ProviderModelsClient> {
        every { state } returns this@ProviderScenario.state
        coEvery { load() } coAnswers { this@ProviderScenario.load() }
        coEvery { query(any()) } coAnswers { this@ProviderScenario.query(firstArg()) }
        coEvery { refresh() } coAnswers { this@ProviderScenario.refresh() }
        coEvery { setDefault(any()) } coAnswers { this@ProviderScenario.setDefault(firstArg()) }
        coEvery { selectProviderDefault(any()) } coAnswers {
            val provider = firstArg<String>()
            val current = catalog()
            if (current?.availableDefaultModel()?.provider == provider) Result.Success(Unit)
            else {
                val model = current?.models?.firstOrNull { it.provider == provider }
                if (model == null) Result.Failure(UiText.Resource(R.string.provider_editor_error_no_image_models))
                else this@ProviderScenario.setDefault(modelRefOf(model)).fold(
                    onSuccess = { Result.Success(Unit) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }
        }
        coEvery { saveProvider(any()) } coAnswers { this@ProviderScenario.saveProvider(firstArg()) }
        coEvery { discardProvider(any()) } coAnswers { this@ProviderScenario.discardProvider(firstArg()) }
    }
    private val authState = MutableStateFlow<ProviderAuthState>(ProviderAuthState.Idle)
    val authMock = mockk<ProviderAuthentication> {
        every { state } returns authState
        coEvery { signIn(any(), any(), any(), any(), any()) } coAnswers {
            this@ProviderScenario.signIn(firstArg(), secondArg(), thirdArg(), arg(3), arg(4))
        }
        coEvery { previewPrompt(any(), any()) } coAnswers {
            this@ProviderScenario.previewPrompt(firstArg(), secondArg())
        }
        every { respond(any(), any()) } answers {
            val token = secondArg<String?>()
            val active = authState.value as? ProviderAuthState.Active
            val activePrompt = active?.activePrompt
            if (active == null || activePrompt == null || activePrompt.prompt !is AuthPrompt.Input ||
                (token != null && active.sessionToken != token)
            ) return@answers Result.Success(Unit)
            val result = dependencies.actions.respond(firstArg())
            if (result is Result.Failure) {
                (authState.value as? ProviderAuthState.Active)?.let { current ->
                    current.activePrompt?.let { prompt ->
                        authState.value = current.copy(activePrompt = prompt.copy(error = result.error))
                    }
                }
            }
            result
        }
        every { choose(any(), any()) } answers {
            val optionId = firstArg<String>()
            val token = secondArg<String?>()
            val active = authState.value as? ProviderAuthState.Active
            val activePrompt = active?.activePrompt
            val prompt = activePrompt?.prompt as? AuthPrompt.Select
            if (active != null && (token == null || active.sessionToken == token) &&
                prompt != null && prompt.options.any { it.id == optionId }
            ) {
                val result = dependencies.actions.respond(optionId)
                if (result is Result.Failure) {
                    authState.value = active.copy(activePrompt = activePrompt.copy(error = result.error))
                }
                result
            } else Result.Success(Unit)
        }
    }
    private var working = false
    private var refreshing = false
    private var rawState = dependencies.service.providers.value
    private var providerDraft: Pair<String, ProviderCatalog>? = null
    private var pendingLoad: Deferred<Result<Unit, String>>? = null
    init { scope.launch { dependencies.service.providers.collect { value -> publishState(value) } } }

    private fun applyRefreshFlag(catalog: ProviderCatalog): ProviderCatalog =
        if (refreshing && !catalog.refreshing) catalog.copy(refreshing = true) else catalog

    private fun publishState(value: ProviderState) {
        rawState = value
        state.value = when (value) {
            is Readiness.Ready -> Readiness.Ready(value.state.copy(catalog = applyRefreshFlag(value.state.catalog), working = working))
            is Readiness.Partial -> Readiness.Partial(
                when (val partial = value.state) {
                    is ProviderSetupState.NeedsDefault -> partial.copy(catalog = applyRefreshFlag(partial.catalog), working = working)
                    is ProviderSetupState.Failed -> partial.copy(working = working)
                },
            )
            Readiness.Loading -> Readiness.Loading
            Readiness.NotSetUp -> Readiness.NotSetUp
        }
    }

    private fun catalog(): ProviderCatalog? = when (val current = rawState) {
        is Readiness.Ready -> current.state.catalog
        is Readiness.Partial -> (current.state as? ProviderSetupState.NeedsDefault)?.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    private suspend fun operation(publish: Boolean = true, action: suspend () -> Result<ProviderCatalog, String>): Result<ProviderCatalog, String> {
        working = true
        publishState(rawState)
        try {
            val result = action()
            currentCoroutineContext().ensureActive()
            if (publish) when (result) {
                is Result.Success -> publishState(fixtureProvider(result.value))
                is Result.Failure -> if (catalog() == null) publishState(Readiness.Partial(ProviderSetupState.Failed(error = UiText.Literal(result.error))))
            }
            return result
        } finally {
            working = false
            publishState(rawState)
        }
    }

    private suspend fun load(): Result<Unit, String> {
        if (catalog() != null) return Result.Success(Unit)
        pendingLoad?.takeUnless { it.isCompleted }?.let { return it.await() }
        val previous = dependencies.service.providers.value
        val pending = scope.async(start = CoroutineStart.LAZY) {
            operation {
                dependencies.actions.load().map { loaded ->
                    if (dependencies.service.providers.value == previous) loaded else when (val current = dependencies.service.providers.value) {
                        is Readiness.Ready -> current.state.catalog
                        is Readiness.Partial -> (current.state as? ProviderSetupState.NeedsDefault)?.catalog ?: loaded
                        Readiness.Loading, Readiness.NotSetUp -> loaded
                    }
                }
            }.map { Unit }
        }
        pendingLoad = pending
        return pending.await()
    }

    private suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> =
        operation(publish = false) { dependencies.actions.query?.invoke(query) ?: catalog()?.let { Result.Success(it) } ?: dependencies.actions.load() }

    private suspend fun refresh(): Result<Unit, String> {
        refreshing = true
        publishState(rawState)
        return try {
            operation {
                dependencies.actions.refresh?.invoke() ?: catalog()?.let { Result.Success(it) } ?: dependencies.actions.load()
            }.map { Unit }
        } finally {
            refreshing = false
            publishState(rawState)
        }
    }

    private suspend fun setDefault(model: ModelRef): Result<Unit, String> = operation { dependencies.actions.setDefault(model) }.map { Unit }

    private suspend fun saveProvider(draftId: String): Result<Unit, String> = operation {
        val draft = providerDraft?.takeIf { it.first == draftId }
            ?: return@operation Result.Failure("No pending connection.")
        providerDraft = null
        Result.Success(draft.second)
    }.map { Unit }

    private suspend fun discardProvider(draftId: String): Result<Unit, String> = operation {
        val current = catalog() ?: ProviderCatalog()
        if (providerDraft?.first == draftId) providerDraft = null
        Result.Success(current.copy(connectedDraftId = current.connectedDraftId?.takeUnless { it == draftId }))
    }.map { Unit }

    private suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, UiText> = coroutineScope {
        val previewId = UUID.randomUUID().toString()
        val prompt = async(start = CoroutineStart.UNDISPATCHED) {
            authState.mapNotNull { auth -> (auth as? ProviderAuthState.Active)?.activePrompt?.prompt }.first()
        }
        val attempt = async { signIn(provider, method, previewId, null) }
        val prepared: Result<AuthPrompt?, UiText> = try {
            select {
                prompt.onAwait { Result.Success(it) }
                attempt.onAwait { result ->
                    result.fold(
                        onSuccess = { Result.Success(null) },
                        onFailure = { Result.Failure(UiText.Literal(it)) },
                    )
                }
            }
        } finally {
            prompt.cancel()
            withContext(NonCancellable) {
                attempt.cancelAndJoin()
                discardProvider(previewId)
            }
        }
        prepared
    }

    private suspend fun signIn(
        provider: String,
        method: String,
        draftId: String? = null,
        prepared: PreparedAuthAnswer? = null,
        sessionToken: String = UUID.randomUUID().toString(),
    ): Result<Unit, String> = coroutineScope {
        var pendingPrepared = prepared
        val observation = launch(start = CoroutineStart.UNDISPATCHED) {
            dependencies.authentication.collectLatest { current ->
                val active = (current as? ProviderAuthState.Active)?.copy(sessionToken = sessionToken)
                    ?: ProviderAuthState.Active(sessionToken = sessionToken)
                val activePrompt = active.activePrompt
                val incoming = activePrompt?.prompt
                val expected = pendingPrepared
                if (incoming != null && expected != null) {
                    pendingPrepared = null
                    if (expected.prompt == incoming) {
                        val result = dependencies.actions.respond(expected.answer)
                        authState.value = when (result) {
                            is Result.Success -> active.copy(activePrompt = null)
                            is Result.Failure -> active.copy(activePrompt = activePrompt.copy(error = result.error))
                        }
                        return@collectLatest
                    }
                }
                authState.value = active
            }
        }
        val pending = scope.async {
            operation {
                val current = catalog()
                dependencies.actions.login(provider, method).map { authenticated ->
                    currentCoroutineContext().ensureActive()
                    if (draftId == null) authenticated
                    else {
                        providerDraft = draftId to authenticated
                        (current ?: ProviderCatalog()).copy(connectedDraftId = draftId)
                    }
                }
            }.map { Unit }
        }
        try { pending.await() }
        catch (cancelled: CancellationException) { dependencies.actions.cancelAuth(); throw cancelled }
        finally { pending.cancel(); observation.cancel(); authState.value = ProviderAuthState.Idle }
    }
}
