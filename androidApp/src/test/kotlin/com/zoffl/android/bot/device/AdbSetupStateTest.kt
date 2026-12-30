package com.zoffl.android.bot.device

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.generation
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.spyk
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AdbSetupStateTest {
    @Before fun ownDiscoveryCallbacksOnTheAppDispatchers() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restoreAppDispatchers() { Dispatchers.resetMain() }

    private fun adbSetup(
        context: Context,
        dispatcher: CoroutineDispatcher,
        connection: AdbConnection? = null,
    ): Pair<AndroidAdbSetup, AdbConnection> {
        val identity = AdbIdentityStore(context, mockDispatchers(dispatcher))
        val conn = connection ?: AdbConnection(AdbTransport(context, identity, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        val setup = AndroidAdbSetup(
            AdbSettingsStore(context, mockDispatchers(dispatcher)),
            conn,
            AdbDiscovery(context, mockDispatchers(dispatcher, Dispatchers.Main.immediate)),
            mockDispatchers(dispatcher),
        )
        return setup to conn
    }

    @Test
    fun connectionWaitTracksConnectionAndDisableWithoutChangingSetup() = runTest {
        val application = RuntimeEnvironment.getApplication()
        val manager = AdbDiscoveryTest.DiscoveryManager()
        val context = spyk(ContextWrapper(application)) {
            every { applicationContext } answers { self as Context }
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val transport = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val connection = mockk<AdbConnection> {
            every { state } returns transport
            coEvery { reconnectHelper() } returns Result.Failure("Android debugging disconnected.")
            coEvery { disconnectTransport(any()) } answers { transport.value = AdbConnectionState.Disconnected(generation = transport.value.generation) }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher, connection)
        setup.start()
        try {
            setup.disconnect().assertSuccess()
            assertEquals("Connect Android debugging in Settings to use device control.", setup.awaitConnection().assertFailure())
            setup.enableAutoConnect().assertSuccess()
            val connected = async(start = CoroutineStart.UNDISPATCHED) { setup.awaitConnection() }
            runCurrent()
            assertFalse(connected.isCompleted)
            transport.value = AdbConnectionState.Connected()
            runCurrent()
            connected.await().assertSuccess()
            transport.value = AdbConnectionState.Disconnected()
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { setup.awaitConnection() }
            runCurrent()
            cancelled.cancelAndJoin()
            assertTrue(setup.state.value.enabled)
            val disabled = async(start = CoroutineStart.UNDISPATCHED) { setup.awaitConnection() }
            runCurrent()
            assertFalse(disabled.isCompleted)
            setup.disconnect().assertSuccess()
            runCurrent()
            assertEquals("Connect Android debugging in Settings to use device control.", disabled.await().assertFailure())
        } finally {
            setup.disconnect().assertSuccess()
            runCurrent()
        }
    }

    @Test
    fun preferenceWriteFailuresCannotEnableOrPreserveAutomaticConnection() = runTest {
        val application = RuntimeEnvironment.getApplication()
        var failure: SecurityException? = null
        val manager = AdbDiscoveryTest.DiscoveryManager()
        val context = spyk(ContextWrapper(application)) {
            every { applicationContext } answers { self as Context }
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
            every { getSharedPreferences(any<String>(), any<Int>()) } answers {
                failure?.let { throw it }
                callOriginal()
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher)
        setup.start()
        try {
            for (message in listOf(null, "Settings storage was denied")) {
                failure = SecurityException(message)
                assertEquals(message ?: "Could not enable automatic Android debugging.", setup.enableAutoConnect().assertFailure())
                assertFalse(setup.state.value.enabled)
                failure = null
                setup.enableAutoConnect().assertSuccess()
                runCurrent()
                assertTrue(setup.state.value.enabled)
                val generation = setup.state.value.setupGeneration
                failure = SecurityException(message)
                assertEquals(message ?: "Could not disable automatic Android debugging.", setup.disconnect().assertFailure())
                runCurrent()
                assertFalse(setup.state.value.enabled)
                assertEquals(generation + 1, setup.state.value.setupGeneration)
            }
            failure = null
            setup.enableAutoConnect().assertSuccess()
            runCurrent()
            assertTrue(setup.state.value.enabled)
        } finally {
            failure = null
            setup.disconnect().assertSuccess()
            runCurrent()
        }
    }

    @Test
    fun unreadableIdentityFailsConnectionWithoutEnablingAutomaticConnection() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val identity = File(context.noBackupFilesDir, "adb-identity.p12").apply { writeText("damaged identity") }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher)
        setup.start()
        repeat(2) {
            assertTrue(setup.connect(1234).assertFailure().isNotEmpty())
        }
        assertFalse(setup.state.value.enabled)
        assertEquals("damaged identity", identity.readText())
        setup.disconnect().assertSuccess()
        runCurrent()
    }

    @Test
    fun rejectsSetupBeforeTheApplicationStarts() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher)
        assertEquals("Device control has not started.", setup.enableAutoConnect().assertFailure())
        assertEquals("Device control has not started.", setup.disconnect().assertFailure())
        assertEquals("Device control has not started.", setup.connect(1234).assertFailure())
        assertEquals("Device control has not started.", setup.awaitConnection().assertFailure())
        assertEquals(AdbSetupState(), setup.state.value)
    }

    @Test
    fun rejectsInvalidConnectionInputsWithoutStartingNativeWork() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher)
        for (port in listOf(-1, 0, 65536)) {
            assertEquals("Enter a valid connection port.", setup.connect(port).assertFailure())
        }
        assertFalse(setup.state.value.enabled)
    }

    @Test
    fun disconnectPersistsDisabledStateAndRejectsAnOldEnableRequest() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher)
        setup.start()
        setup.enableAutoConnect().assertSuccess()
        runCurrent()
        assertTrue(setup.state.value.enabled)
        assertTrue(context.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", false))
        val previousGeneration = setup.state.value.setupGeneration
        setup.disconnect().assertSuccess()
        runCurrent()
        assertFalse(setup.state.value.enabled)
        assertEquals(previousGeneration + 1, setup.state.value.setupGeneration)
        assertFalse(context.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", true))
        assertEquals("Android debugging setup was cancelled.", setup.enableAutoConnect(previousGeneration).assertFailure())
        assertFalse(setup.state.value.enabled)
        setup.enableAutoConnect().assertSuccess()
        runCurrent()
        assertTrue(setup.state.value.enabled)
        setup.disconnect().assertSuccess()
        runCurrent()
    }

    @Test
    fun disconnectRacingWithConnectReturnsFailureAndDisconnectsStaleTransport() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        lateinit var setup: AndroidAdbSetup
        var disconnectJob: Job? = null
        val connection = mockk<AdbConnection> {
            every { state } returns connectionState
            coEvery { reconnectHelper() } returns Result.Failure("Android debugging disconnected.")
            coEvery { disconnectTransport(any()) } just runs
            coEvery { connect(1234, any()) } coAnswers {
                disconnectJob = launch { setup.disconnect() }
                setup.state.first { it.setupGeneration > 0 }
                Result.Success(Unit)
            }
        }
        setup = AndroidAdbSetup(
            AdbSettingsStore(context, mockDispatchers(dispatcher)),
            connection,
            AdbDiscovery(context, mockDispatchers(dispatcher, Dispatchers.Main.immediate)),
            mockDispatchers(dispatcher),
        )
        setup.start()

        assertEquals("Android debugging setup was cancelled.", setup.connect(1234).assertFailure())
        disconnectJob?.join()
        runCurrent()
        assertFalse(setup.state.value.enabled)
        coVerify(atLeast = 1) { connection.disconnectTransport(any()) }
    }

    @Test
    fun restoresSavedAutoConnectOnlyOnFirstStart() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("adb", Context.MODE_PRIVATE)
        preferences.edit().putBoolean("enabled", true).commit()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val [setup] = adbSetup(context, dispatcher)
        setup.start()
        runCurrent()
        assertTrue(setup.state.value.enabled)
        setup.disconnect().assertSuccess()
        preferences.edit().putBoolean("enabled", true).commit()
        setup.start()
        runCurrent()
        assertFalse(setup.state.value.enabled)
        setup.disconnect().assertSuccess()
        runCurrent()
    }
}
