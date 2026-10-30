package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.ModelReadiness
import com.zoffl.mybot.ui.settings.FakeProviderSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.*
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

    @Test fun initializationRetainsItsBackendAndPublishesSuccessAndFailure() = test {
        for (fail in listOf(false, true)) {
            val state = AppStateService()
            val session = FakeProviderSession().apply { loadAction = { if (fail) Result.Failure("Startup failed") else Result.Success(configured) } }
            val providers = ProviderSessions(state) { session }
            try {
                if (fail) providers.load().assertFailure() else providers.load().assertSuccess()
                assertFalse(session.closed)
                if (fail) {
                    assertEquals(ModelReadiness.Unavailable, state.state.value.modelReadiness)
                    assertEquals("Startup failed", state.state.value.providerFailure)
                } else {
                    assertEquals(configured, state.state.value.providerCatalog)
                    assertTrue(state.state.value.readiness.model)
                }
            } finally { providers.close() }
        }
    }

    @Test fun cancellingTheInitializerDoesNotCancelTheOwnersLoad() = test {
        val pending = CompletableDeferred<ProviderCatalog>()
        val state = AppStateService()
        val session = FakeProviderSession().apply { loadAction = { Result.Success(pending.await()) } }
        val providers = ProviderSessions(state) { session }
        try {
            val operation = async { providers.load() }
            runCurrent(); operation.cancel(); pending.complete(configured); runCurrent()
            assertTrue(operation.isCancelled)
            assertFalse(session.closed)
            assertEquals(configured, state.state.value.providerCatalog)
            assertEquals(configured, providers.load().assertSuccess())
        } finally { providers.close() }
    }

    @Test fun lateInitializationCannotReplaceNewerSharedReadiness() = test {
        for (authenticated in listOf(false, true)) {
            val pending = CompletableDeferred<ProviderCatalog>()
            val state = AppStateService()
            val session = FakeProviderSession().apply { loadAction = { Result.Success(pending.await()) } }
            val providers = ProviderSessions(state) { session }
            try {
                val operation = async { providers.load() }
                runCurrent()
                val latest = if (authenticated) configured else configured.copy(providers = configured.providers.map { it.copy(configured = false) })
                state.publishCatalog(latest)
                pending.complete(if (authenticated) ProviderCatalog() else configured)
                assertEquals(latest, operation.await().assertSuccess())
                assertEquals(latest, state.state.value.providerCatalog)
            } finally { providers.close() }
        }
    }
}
