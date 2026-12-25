package com.zoffl.android.bot.device

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.EqMatcher
import io.mockk.coEvery
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.AtomicFile
import android.net.nsd.NsdServiceInfo
import android.net.nsd.NsdManager
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.android.bot.stateful.device.generation

@RunWith(RobolectricTestRunner::class)
@Config(application = AdbSetupDiscoveryTest.NativeApplication::class, sdk = [37])
@OptIn(ExperimentalCoroutinesApi::class)
class AdbSetupDiscoveryTest {
    @Before fun ownDiscoveryCallbacksOnTheAppDispatchers() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restoreAppDispatchers() { Dispatchers.resetMain(); unmockkConstructor(AtomicFile::class) }

    @get:Rule val temporary = TemporaryFolder()

    private fun adbSetup(context: Context, dispatcher: CoroutineDispatcher, connection: AdbConnection? = null): AndroidAdbSetup {
        val identity = AdbIdentityStore(context, mockDispatchers(dispatcher))
        val conn = connection ?: AdbConnection(AdbTransport(context, identity, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        return AndroidAdbSetup(conn, AdbSettingsStore(context, mockDispatchers(dispatcher)), AdbPairingClient(identity, mockDispatchers(dispatcher)), AdbDiscovery(context, mockDispatchers(dispatcher, Dispatchers.Main.immediate)), mockDispatchers(dispatcher))
    }

    @Test
    fun autoConnectRestartsAfterServiceInfoRegistrationFailsWithoutAnotherFoundEvent() = runTest {
        val app = RuntimeEnvironment.getApplication() as NativeApplication
        val manager = AdbDiscoveryTest.DiscoveryManager()
        val context = spyk(ContextWrapper(app)) {
            every { applicationContext } answers { self as Context }
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = adbSetup(context, dispatcher)
        setup.start()
        setup.enableAutoConnect().assertSuccess()
        try {
            runCurrent()
            val first = checkNotNull(manager.listener)
            val endpoint = NsdServiceInfo().apply {
                serviceName = "local-phone"
                port = 1234
                hostAddresses = listOf(InetAddress.getByName("127.0.0.1"))
            }
            first.onServiceFound(endpoint)
            manager.registrations.single().onServiceInfoCallbackRegistrationFailed(1)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertNotSame(first, checkNotNull(manager.listener))
            assertTrue(setup.state.value.enabled)
        } finally { setup.disconnect().assertSuccess(); runCurrent() }
    }

    @Test
    fun autoConnectRestartsDiscoveryAfterAStartupFailureAndStopsAfterDisconnect() = runTest {
        val app = RuntimeEnvironment.getApplication() as NativeApplication
        val manager = AdbDiscoveryTest.DiscoveryManager()
        val context = spyk(ContextWrapper(app)) {
            every { applicationContext } answers { self as Context }
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = adbSetup(context, dispatcher)
        setup.start()
        setup.enableAutoConnect().assertSuccess()
        try {
            runCurrent()
            val first = checkNotNull(manager.listener)
            first.onStartDiscoveryFailed("_adb-tls-connect._tcp.", 1)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            val second = checkNotNull(manager.listener)
            assertNotSame(first, second)
            setup.disconnect().assertSuccess()
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertSame(second, manager.listener)
            assertFalse(setup.state.value.enabled)
        } finally { setup.disconnect().assertSuccess(); runCurrent() }
    }

    @Test
    fun disconnectDuringDiscoveryCleanupRestartsAfterBackoff() = runTest {
        val app = RuntimeEnvironment.getApplication() as NativeApplication
        val manager = AdbDiscoveryTest.DiscoveryManager()
        val context = spyk(ContextWrapper(app)) {
            every { applicationContext } answers { self as Context }
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val connection = mockk<AdbConnection> {
            every { state } returns connectionState.asStateFlow()
            coEvery { restartHelper() } returns Result.Failure("Android debugging disconnected.")
            coEvery { disconnectTransport(any()) } answers {
                connectionState.value = AdbConnectionState.Disconnected(generation = connectionState.value.generation + 1)
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = adbSetup(context, dispatcher, connection)
        setup.start()
        setup.enableAutoConnect().assertSuccess()
        try {
            runCurrent()
            val first = checkNotNull(manager.listener)
            every { manager.mock.stopServiceDiscovery(any()) } answers {
                manager.stopped = true
                if (firstArg<NsdManager.DiscoveryListener>() === first) {
                    connectionState.value = AdbConnectionState.Disconnected(generation = 2)
                }
            }

            connectionState.value = AdbConnectionState.Connected(generation = 1)
            runCurrent()

            assertEquals(2L, connectionState.value.generation)
            advanceTimeBy(1_000)
            runCurrent()
            assertNotSame(first, checkNotNull(manager.listener))
            assertTrue(setup.state.value.enabled)
        } finally { setup.disconnect().assertSuccess(); runCurrent() }
    }

    @Test
    fun automaticDiscoveryWaitsForAnActiveConnectionAttemptToFinish() = runTest {
        val app = RuntimeEnvironment.getApplication() as NativeApplication
        val manager = AdbDiscoveryTest.DiscoveryManager()
        val context = spyk(ContextWrapper(app)) {
            every { applicationContext } answers { self as Context }
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connecting())
        val connection = mockk<AdbConnection> {
            every { state } returns connectionState.asStateFlow()
            coEvery { restartHelper() } returns Result.Failure("Android debugging disconnected.")
            coEvery { disconnectTransport(any()) } answers {
                connectionState.value = AdbConnectionState.Disconnected(generation = connectionState.value.generation + 1)
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = adbSetup(context, dispatcher, connection)
        setup.start()
        setup.enableAutoConnect().assertSuccess()
        try {
            runCurrent()
            assertEquals(null, manager.listener)

            connectionState.value = AdbConnectionState.Disconnected(generation = 1)
            runCurrent()

            assertTrue(manager.listener != null)
        } finally { setup.disconnect().assertSuccess(); runCurrent() }
    }

    @Test
    fun damagedIdentityRetriesWithBoundedBackoffAndStopsWhenDiscoveryLosesItsEndpoint() = runTest {
        val directory = temporary.newFolder()
        val identity = File(directory, "adb-identity.p12").apply { writeText("damaged identity") }
        val app = RuntimeEnvironment.getApplication() as NativeApplication
        app.identityFile = identity
        val manager = AdbDiscoveryTest.DiscoveryManager()
        mockkConstructor(AtomicFile::class)
        every { constructedWith<AtomicFile>(EqMatcher(identity)).baseFile } returns identity
        every { constructedWith<AtomicFile>(EqMatcher(identity)).openRead() } answers {
            app.reads++
            FileInputStream(identity)
        }
        val context = spyk(ContextWrapper(app)) {
            every { applicationContext } answers { self as Context }
            every { noBackupFilesDir } returns directory
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = adbSetup(context, dispatcher)
        setup.start()
        setup.enableAutoConnect().assertSuccess()
        try {
            runCurrent()
            val listener = checkNotNull(manager.listener)
            val endpoint = NsdServiceInfo().apply {
                serviceName = "local-phone"
                port = 1234
                hostAddresses = listOf(InetAddress.getByName("127.0.0.1"))
            }
            listener.onServiceFound(endpoint)
            val callback = manager.registrations.single()
            callback.onServiceUpdated(endpoint)
            runCurrent()
            assertEquals(1, app.reads)
            setup.enableAutoConnect().assertSuccess()
            runCurrent()
            assertSame(listener, manager.listener)
            for ((index, interval) in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L).withIndex()) {
                advanceTimeBy(interval - 1)
                runCurrent()
                assertEquals(index + 1, app.reads)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(index + 2, app.reads)
            }
            callback.onServiceLost()
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(8, app.reads)
            assertTrue(setup.state.value.enabled)
            assertFalse(manager.stopped)
            callback.onServiceUpdated(endpoint)
            runCurrent()
            assertEquals(9, app.reads)
            setup.disconnect().assertSuccess()
            runCurrent()
            assertTrue(manager.stopped)
            assertFalse(setup.state.value.enabled)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(9, app.reads)
            assertEquals("damaged identity", identity.readText())
        } finally { setup.disconnect().assertSuccess(); runCurrent() }
    }

    class NativeApplication : Application() {
        var identityFile: File? = null
        var reads = 0
    }

}
