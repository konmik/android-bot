package com.zoffl.android.bot.ui

import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.readiness.SetupPartial
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchSettings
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
import kotlin.test.assertIs
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class SetupReadinessTest {
    private class Fixture(dispatcher: CoroutineDispatcher) {
        val provider = MutableStateFlow<ProviderState>(readyProvider())
        val device = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val credential = MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None)))
        val search = MutableStateFlow<SearchState>(readySearch())
        val readiness = fixtureReadiness(provider, device, credential, search, dispatcher)
    }

    @Test
    fun initialStateUsesAllCurrentDependencyValues() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val ready = assertIs<SetupReady>(fixture.readiness.state.value)
        assertEquals(fixture.provider.value, Readiness.Ready(ready.provider))
        assertEquals(fixture.device.value, Readiness.Ready(ready.device))
        assertEquals(fixture.credential.value, Readiness.Ready(ready.credential))
        assertEquals(fixture.search.value, Readiness.Ready(ready.search))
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
        fixture.search.value = Readiness.Partial(SearchSetupState.NeedsDefault(SearchSettings()))
        runCurrent()
        assertIs<SetupPartial>(fixture.readiness.state.value)
    }

    @Test
    fun stateReflectsReadinessLossAndRecovery() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        runCurrent()
        fixture.device.value = Readiness.NotSetUp
        assertIs<SetupReady>(fixture.readiness.state.value)
        runCurrent()
        assertIs<SetupPartial>(fixture.readiness.state.value)
        fixture.device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertIs<SetupReady>(fixture.readiness.state.value)
    }

    @Test
    fun allObserversShareTheSameReadiness() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val first = mutableListOf<Any>()
        val second = mutableListOf<Any>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.readiness.state.collect { first.add(it) } }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { fixture.readiness.state.collect { second.add(it) } }
        runCurrent()
        fixture.device.value = Readiness.NotSetUp
        runCurrent()
        assertSame(first.last(), second.last())
        assertIs<SetupPartial>(first.last())
        fixture.device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertSame(first.last(), second.last())
        assertIs<SetupReady>(first.last())
    }
}
