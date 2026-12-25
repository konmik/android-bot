package com.zoffl.android.bot.device

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import android.app.Application
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbEndpoint

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AdbDiscoveryTest {
    @Before fun ownDiscoveryCallbacksOnTheAppDispatchers() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun restoreAppDispatchers() { Dispatchers.resetMain() }

    @Test
    fun publishesOnlyLocalValidEndpointsAndRemovesLostServices() = runTest {
        val manager = DiscoveryManager()
        val context = spyk(RuntimeEnvironment.getApplication()) {
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val results = mutableListOf<Result<List<AdbEndpoint>, String>>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery(context, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate)).endpoints("_adb-tls-connect._tcp.").collect { results += it }
        }
        assertEquals(emptyList<AdbEndpoint>(), results.last().assertSuccess())
        val listener = checkNotNull(manager.listener)
        listener.onDiscoveryStarted("_adb-tls-connect._tcp.")
        listener.onServiceFound(service("phone", 1234, "127.0.0.1"))
        listener.onServiceFound(service("phone", 1234, "127.0.0.1"))
        assertEquals(1, manager.registrations.size)
        val callback = manager.registrations.single()
        callback.onServiceUpdated(service("phone", 1234, "127.0.0.1"))
        assertEquals(listOf(AdbEndpoint("phone", 1234)), results.last().assertSuccess())
        callback.onServiceUpdated(service("phone", 1234, "192.0.2.1"))
        assertEquals(emptyList<AdbEndpoint>(), results.last().assertSuccess())
        for (port in listOf(0, 65536)) {
            callback.onServiceUpdated(service("phone", port, "127.0.0.1"))
            assertEquals(emptyList<AdbEndpoint>(), results.last().assertSuccess())
        }
        callback.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        callback.onServiceLost()
        assertEquals(emptyList<AdbEndpoint>(), results.last().assertSuccess())
        callback.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        listener.onServiceLost(service("phone", 4321, "127.0.0.1"))
        assertEquals(emptyList<AdbEndpoint>(), results.last().assertSuccess())
        assertEquals(listOf(callback), manager.unregistered)
        callback.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        assertEquals(emptyList<AdbEndpoint>(), results.last().assertSuccess())
        collection.cancel()
        assertTrue(manager.stopped)
    }

    @Test
    fun ignoresRetiredCallbacksAndClosesAllRegistrationsOnCancellation() = runTest {
        val manager = DiscoveryManager()
        val context = spyk(RuntimeEnvironment.getApplication()) {
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val results = mutableListOf<Result<List<AdbEndpoint>, String>>()
        val collection = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery(context, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate)).endpoints("connect").collect { results += it }
        }
        val listener = checkNotNull(manager.listener)
        val service = service("phone", 1234, "127.0.0.1")
        listener.onServiceFound(service)
        val retired = manager.registrations.single()
        listener.onServiceLost(service)
        listener.onServiceFound(service)
        val active = manager.registrations.last()
        active.onServiceUpdated(service)
        retired.onServiceInfoCallbackRegistrationFailed(2)
        retired.onServiceUpdated(service("phone", 4321, "127.0.0.1"))
        retired.onServiceLost()
        assertEquals(listOf(AdbEndpoint("phone", 1234)), results.last().assertSuccess())
        active.onServiceInfoCallbackUnregistered()
        listener.onStopDiscoveryFailed("connect", 3)
        listener.onDiscoveryStopped("connect")
        collection.cancel()
        assertEquals(listOf(retired, active), manager.unregistered)
        val before = results.toList()
        active.onServiceUpdated(service)
        active.onServiceLost()
        active.onServiceInfoCallbackRegistrationFailed(4)
        listener.onServiceFound(service("later", 4321, "127.0.0.1"))
        assertEquals(2, manager.registrations.size)
        assertEquals(before, results)
    }

    @Test
    fun serviceInfoRegistrationFailureEndsDiscoveryAndIgnoresLaterCallbacks() = runTest {
        val manager = DiscoveryManager()
        val context = spyk(RuntimeEnvironment.getApplication()) {
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val results = mutableListOf<Result<List<AdbEndpoint>, String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery(context, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate)).endpoints("connect").collect { results += it }
        }
        val listener = checkNotNull(manager.listener)
        val service = service("phone", 1234, "127.0.0.1")
        listener.onServiceFound(service)
        val callback = manager.registrations.single()
        callback.onServiceInfoCallbackRegistrationFailed(7)
        assertTrue(results.last().assertFailure().contains("7"))
        assertTrue(manager.stopped)
        val before = results.toList()
        callback.onServiceUpdated(service)
        callback.onServiceLost()
        callback.onServiceInfoCallbackRegistrationFailed(8)
        listener.onServiceFound(service("later", 4321, "127.0.0.1"))
        assertEquals(before, results)
        assertEquals(1, manager.registrations.size)
    }

    @Test
    fun discoveryFailureIsReturnedAndStopsTheSubscription() = runTest {
        val manager = DiscoveryManager()
        val context = spyk(RuntimeEnvironment.getApplication()) {
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val results = mutableListOf<Result<List<AdbEndpoint>, String>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery(context, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate)).endpoints("connect").collect { results += it }
        }
        checkNotNull(manager.listener).onStartDiscoveryFailed("connect", 7)
        assertTrue(results.last().assertFailure().contains("7"))
        assertTrue(manager.stopped)
    }

    @Test
    fun registrationAndDiscoveryExceptionsAreReportedAndCleanupFailuresAreContained() = runTest {
        val manager = DiscoveryManager()
        val context = spyk(RuntimeEnvironment.getApplication()) {
            every { getSystemService(Context.NSD_SERVICE) } returns manager.mock
        }
        val results = mutableListOf<Result<List<AdbEndpoint>, String>>()
        manager.registrationFailure = IllegalStateException("registration unavailable")
        manager.cleanupFailure = IllegalStateException("cleanup unavailable")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery(context, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate)).endpoints("connect").collect { results += it }
        }
        checkNotNull(manager.listener).onServiceFound(service("phone", 1234, "127.0.0.1"))
        assertEquals("registration unavailable", results.last().assertFailure())
        assertTrue(manager.stopped)
        assertEquals(1, manager.unregistered.size)
        results.clear()
        manager.discoveryFailure = IllegalStateException("discovery unavailable")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            AdbDiscovery(context, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate)).endpoints("connect").collect { results += it }
        }
        assertEquals("discovery unavailable", results.first().assertFailure())
    }

    private fun service(name: String, port: Int, address: String) = NsdServiceInfo().apply {
        serviceName = name
        this.port = port
        hostAddresses = listOf(InetAddress.getByName(address))
    }

    class DiscoveryManager {
        var listener: NsdManager.DiscoveryListener? = null
        val registrations = mutableListOf<NsdManager.ServiceInfoCallback>()
        val unregistered = mutableListOf<NsdManager.ServiceInfoCallback>()
        var stopped = false
        var discoveryFailure: Exception? = null
        var registrationFailure: Exception? = null
        var cleanupFailure: Exception? = null

        val mock = mockk<NsdManager> {
            every { discoverServices(any<String>(), any<Int>(), any<Network>(), any<Executor>(), any<NsdManager.DiscoveryListener>()) } answers {
                listener = arg(4)
                discoveryFailure?.let { throw it }
            }
            every { registerServiceInfoCallback(any<NsdServiceInfo>(), any<Executor>(), any<NsdManager.ServiceInfoCallback>()) } answers {
                registrations += thirdArg<NsdManager.ServiceInfoCallback>()
                registrationFailure?.let { throw it }
            }
            every { unregisterServiceInfoCallback(any()) } answers {
                unregistered += firstArg<NsdManager.ServiceInfoCallback>()
                cleanupFailure?.let { throw it }
            }
            every { stopServiceDiscovery(any()) } answers {
                stopped = true
                cleanupFailure?.let { throw it }
            }
        }
    }
}
