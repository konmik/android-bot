package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.ModelReadiness
import com.zoffl.mybot.ui.settings.FakeProviderSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderInitializationTest {
    private fun test(action: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { action() } finally { Dispatchers.resetMain() }
    }

    private val choice = AvailableModel("test", "model", "Model")
    private val configured = ProviderCatalog(
        providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
        models = listOf(choice), defaultModel = choice.ref)

    @Test fun initializationClosesItsSessionAfterSuccessAndFailure() = test {
        for (fail in listOf(false, true)) {
            val state = AppStateService()
            val session = FakeProviderSession().apply { loadAction = { if (fail) Result.Failure("Startup failed") else Result.Success(configured) } }
            initializeProviderState(ProviderSessions { session }, state)
            assertTrue(session.closed)
            if (fail) {
                assertEquals(ModelReadiness.Unavailable, state.state.value.modelReadiness)
                assertEquals("Startup failed", state.state.value.providerFailure)
            } else {
                assertEquals(configured, state.state.value.providerCatalog)
                assertTrue(state.state.value.readiness.model)
            }
        }
    }

    @Test fun cancelledInitializationClosesItsSessionAndRejectsLateSuccessOrFailure() = test {
        for (fail in listOf(false, true)) {
            val pending = CompletableDeferred<ProviderCatalog>()
            val state = AppStateService()
            val original = state.state.value
            val session = FakeProviderSession().apply {
                loadAction = {
                    val catalog = withContext(NonCancellable) { pending.await() }
                    if (fail) Result.Failure("Late startup failure") else Result.Success(catalog)
                }
            }
            val operation = launch { initializeProviderState(ProviderSessions { session }, state) }
            runCurrent()
            operation.cancel()
            pending.complete(configured)
            runCurrent()
            assertTrue(session.closed)
            assertTrue(operation.isCancelled)
            assertEquals(original, state.state.value)
        }
    }

    @Test fun lateInitializationCannotReplaceANewerAuthenticatedOrUnauthenticatedChoice() = test {
        for (authenticated in listOf(false, true)) {
            val pending = CompletableDeferred<ProviderCatalog>()
            val state = AppStateService()
            val session = FakeProviderSession().apply { loadAction = { Result.Success(pending.await()) } }
            val operation = launch { initializeProviderState(ProviderSessions { session }, state) }
            runCurrent()
            val latest = if (authenticated) configured else configured.copy(providers = configured.providers.map { it.copy(configured = false) })
            state.publishCatalog(latest)
            val expected = state.state.value
            pending.complete(if (authenticated) ProviderCatalog() else configured)
            operation.join()
            assertTrue(session.closed)
            assertEquals(expected, state.state.value)
        }
    }
}
