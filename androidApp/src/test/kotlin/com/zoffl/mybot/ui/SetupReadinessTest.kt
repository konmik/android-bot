package com.zoffl.mybot.ui

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SetupReadinessTest {
    private class Fixture(dispatcher: CoroutineDispatcher) {
        val provider = MutableStateFlow<ProviderState>(readyProvider())
        val device = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val credential = MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None)))
        val search = MutableStateFlow<SearchState>(readySearch())
        val readiness = SetupReadiness(provider, device, credential, search, dispatcher)
    }

    @Test
    fun initialStateUsesAllCurrentDependencyValues() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val ready = assertIs<SetupReady>(fixture.readiness.state.value)
        assertEquals(fixture.provider.value, Readiness.Ready(ready.provider))
        assertEquals(fixture.device.value, Readiness.Ready(ready.device))
        assertEquals(fixture.credential.value, Readiness.Ready(ready.credential))
        assertEquals(fixture.search.value, Readiness.Ready(ready.search))
        assertTrue(fixture.readiness.canProceed())
    }

    @Test
    fun everyDependencyMustBeReadyAndRecoversWhenSetupReturns() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        runCurrent()
        for (unavailable in listOf(Readiness.Loading, Readiness.NotSetUp)) {
            fixture.provider.value = unavailable
            runCurrent()
            assertIs<SetupPartial>(fixture.readiness.state.value)
            fixture.provider.value = readyProvider()
            runCurrent()
            assertIs<SetupReady>(fixture.readiness.state.value)
            fixture.device.value = unavailable
            runCurrent()
            assertIs<SetupPartial>(fixture.readiness.state.value)
            fixture.device.value = Readiness.Ready(DeviceControlState())
            runCurrent()
            assertIs<SetupReady>(fixture.readiness.state.value)
            fixture.credential.value = unavailable
            runCurrent()
            assertIs<SetupPartial>(fixture.readiness.state.value)
            fixture.credential.value = Readiness.Ready(ScreenCredentialState(CredentialKind.None))
            runCurrent()
            assertIs<SetupReady>(fixture.readiness.state.value)
            fixture.search.value = unavailable
            runCurrent()
            assertIs<SetupPartial>(fixture.readiness.state.value)
            fixture.search.value = readySearch()
            runCurrent()
            assertIs<SetupReady>(fixture.readiness.state.value)
        }
        fixture.search.value = Readiness.Partial(SearchSetupState(SearchSettings()))
        runCurrent()
        assertIs<SetupPartial>(fixture.readiness.state.value)
        assertFalse(fixture.readiness.canProceed())
    }

    @Test
    fun commandsRejectReadinessLossBeforeThePublishedStateCatchesUp() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        runCurrent()
        fixture.device.value = Readiness.NotSetUp
        assertIs<SetupReady>(fixture.readiness.state.value)
        assertFalse(fixture.readiness.canProceed())
        runCurrent()
        assertIs<SetupPartial>(fixture.readiness.state.value)
        fixture.device.value = Readiness.Ready(DeviceControlState())
        assertTrue(fixture.readiness.canProceed())
    }

    @Test
    fun allObserversShareTheSameReadinessAndWaitForFreshReadyState() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val first = mutableListOf<Any>()
        val second = mutableListOf<Any>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.readiness.state.collect { first.add(it) } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.readiness.state.collect { second.add(it) } }
        runCurrent()
        fixture.device.value = Readiness.NotSetUp
        var entered = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            fixture.readiness.awaitReady()
            entered = true
        }
        assertFalse(entered)
        runCurrent()
        assertFalse(entered)
        assertSame(first.last(), second.last())
        assertIs<SetupPartial>(first.last())
        fixture.device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertTrue(entered)
        assertSame(first.last(), second.last())
        assertIs<SetupReady>(first.last())
    }

    @Test
    fun readinessRecoveryBeforePublishedLossStillReleasesTheWaiter() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        runCurrent()
        fixture.device.value = Readiness.NotSetUp
        var entered = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            fixture.readiness.awaitReady()
            entered = true
        }
        assertFalse(entered)
        fixture.device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertTrue(entered)
        assertIs<SetupReady>(fixture.readiness.state.value)
    }

    @Test
    fun credentialDraftNeverPrintsSecret() {
        val secret = "Private % 42"
        val draft = ScreenCredentialDraft(CredentialKind.Password, secret.toCharArray())
        assertFalse(draft.toString().contains(secret))
        draft.close()
        assertFalse(draft.toString().contains(secret))
    }
}
