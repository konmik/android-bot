package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProvidersViewModelTest {
    @Test fun openingProvidersLoadsOnceAndAFreshEntryCanRecoverAfterFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var attempts = 0
            val catalog = ProviderCatalog()
            val session = ProviderScenario().apply {
                state.value = Readiness.Partial(ProviderSetupState(error = "Startup failed"))
                loadAction = {
                    if (++attempts == 1) Result.Failure("Still unavailable") else Result.Success(catalog)
                }
            }
            val first = ProvidersViewModel(session.mock)
            store.put("providers", first)
            runCurrent()
            assertEquals(1, attempts)
            assertEquals(session.state.value, first.state.value)

            val second = ProvidersViewModel(session.mock)
            store.put("providers", second)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(providerFixtureState(catalog), second.state.value)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun leavingProvidersCancelsItsWaitForTheCatalogue() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val cancelled = CompletableDeferred<Unit>()
        try {
            val session = ProviderScenario().apply {
                loadAction = { try { awaitCancellation() } finally { cancelled.complete(Unit) } }
            }
            val model = ProvidersViewModel(session.mock)
            store.put("providers", model)
            runCurrent()

            store.clear()
            runCurrent()

            assertTrue(cancelled.isCompleted)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
