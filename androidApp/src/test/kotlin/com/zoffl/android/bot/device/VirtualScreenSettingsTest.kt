package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.device.VirtualScreenSettingsState
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VirtualScreenSettingsTest {
    @Test
    fun loadsSavedAlwaysOnSettingAndSyncsAcrossConnectionsAndToggles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected(0L))
        var persisted = true
        val store = mockk<AdbSettingsStore> {
            coEvery { isVirtualScreenAlwaysOn() } answers { Result.Success(persisted) }
            coEvery { setVirtualScreenAlwaysOn(any()) } answers {
                persisted = firstArg()
                Result.Success(Unit)
            }
        }
        val synced = mutableListOf<Boolean>()
        val transport = mockk<AdbTransport> {
            coEvery { setVirtualScreenAlwaysOn(any()) } answers {
                synced += firstArg<Boolean>()
                Result.Success(Unit)
            }
        }
        val connection = mockk<AdbConnection> {
            every { state } returns connectionState
        }

        val settings = VirtualScreenSettings(store, connection, transport, mockDispatchers(dispatcher))
        settings.ensureLoaded().assertSuccess()
        runCurrent()
        assertEquals(VirtualScreenSettingsState.Loaded(alwaysOn = true), settings.state.value)
        assertTrue(synced.isEmpty())

        connectionState.value = AdbConnectionState.Connected(1L)
        runCurrent()
        assertEquals(listOf(true), synced)

        settings.setAlwaysOn(false).assertSuccess()
        runCurrent()
        assertEquals(VirtualScreenSettingsState.Loaded(alwaysOn = false), settings.state.value)
        assertEquals(listOf(true, false), synced)

        connectionState.value = AdbConnectionState.Disconnected(2L)
        runCurrent()
        connectionState.value = AdbConnectionState.Connected(3L)
        runCurrent()
        assertEquals(listOf(true, false, false), synced)
        coVerify(exactly = 1) { store.setVirtualScreenAlwaysOn(false) }
    }

    @Test
    fun failedSavePreservesPreviousAlwaysOnValueAndReportsError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = mockk<AdbSettingsStore> {
            coEvery { isVirtualScreenAlwaysOn() } returns Result.Success(false)
            coEvery { setVirtualScreenAlwaysOn(true) } returns Result.Failure("Disk full")
        }

        val settings = VirtualScreenSettings(store, mockAdbConnection(), mockk(), mockDispatchers(dispatcher))
        settings.ensureLoaded().assertSuccess()
        runCurrent()
        assertEquals(VirtualScreenSettingsState.Loaded(alwaysOn = false), settings.state.value)

        assertEquals("Disk full", settings.setAlwaysOn(true).assertFailure())
        runCurrent()
        assertEquals(VirtualScreenSettingsState.Loaded(alwaysOn = false), settings.state.value)
    }

    @Test
    fun failedLoadKeepsUnloadedStateAndReportsError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = mockk<AdbSettingsStore> {
            coEvery { isVirtualScreenAlwaysOn() } returns Result.Failure("Read failed")
        }

        val settings = VirtualScreenSettings(store, mockAdbConnection(), mockk(), mockDispatchers(dispatcher))
        assertEquals("Read failed", settings.ensureLoaded().assertFailure())
        assertEquals(VirtualScreenSettingsState.Unloaded, settings.state.value)
    }

    @Test
    fun loadAndSaveTimeoutsReturnFailureWithoutCancellingCaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var shouldHangLoad = true
        val store = mockk<AdbSettingsStore> {
            coEvery { isVirtualScreenAlwaysOn() } coAnswers {
                if (shouldHangLoad) awaitCancellation()
                Result.Success(false)
            }
            coEvery { setVirtualScreenAlwaysOn(true) } coAnswers { awaitCancellation() }
        }

        val settings = VirtualScreenSettings(store, mockAdbConnection(), mockk(), mockDispatchers(dispatcher))
        assertEquals("Could not read virtual screen setting.", settings.ensureLoaded().assertFailure())
        assertTrue(isActive)
        assertEquals(VirtualScreenSettingsState.Unloaded, settings.state.value)

        shouldHangLoad = false
        settings.ensureLoaded().assertSuccess()
        assertEquals(VirtualScreenSettingsState.Loaded(alwaysOn = false), settings.state.value)

        assertEquals("Could not save the virtual screen setting.", settings.setAlwaysOn(true).assertFailure())
        assertTrue(isActive)
        assertEquals(VirtualScreenSettingsState.Loaded(alwaysOn = false), settings.state.value)
    }

    @Test
    fun transportSyncExceptionRetriesAndDoesNotStopFutureSyncs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(1L))
        val store = mockk<AdbSettingsStore> {
            coEvery { isVirtualScreenAlwaysOn() } returns Result.Success(true)
        }
        var attempts = 0
        val transport = mockk<AdbTransport> {
            coEvery { setVirtualScreenAlwaysOn(true) } coAnswers {
                attempts += 1
                if (attempts == 1) throw IllegalStateException("Transport busy")
                Result.Success(Unit)
            }
        }
        val connection = mockk<AdbConnection> {
            every { state } returns connectionState
        }

        val settings = VirtualScreenSettings(store, connection, transport, mockDispatchers(dispatcher))
        settings.ensureLoaded().assertSuccess()
        runCurrent()
        assertEquals(1, attempts)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, attempts)

        connectionState.value = AdbConnectionState.Connected(2L)
        runCurrent()
        assertEquals(3, attempts)
    }
}
