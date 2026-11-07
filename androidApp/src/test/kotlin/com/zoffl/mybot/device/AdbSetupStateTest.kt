package com.zoffl.mybot.device

import io.mockk.every
import io.mockk.spyk
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbSetupState

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AdbSetupStateTest {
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
        val setup = AndroidAdbSetup(AdbConnection(context, AdbInputLeases(), dispatcher), dispatcher)
        setup.start(context)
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
    fun unreadableIdentityFailsPairingAndConnectionWithoutEnablingAutomaticConnection() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val identity = File(context.noBackupFilesDir, "adb-identity.p12").apply { writeText("damaged identity") }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = AndroidAdbSetup(AdbConnection(context, AdbInputLeases(), dispatcher), dispatcher)
        setup.start(context)
        repeat(2) {
            assertTrue(setup.pair(1234, "123456").assertFailure().isNotEmpty())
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
        val setup = AndroidAdbSetup(AdbConnection(context, AdbInputLeases(), dispatcher), dispatcher)
        assertEquals("Device control has not started.", setup.enableAutoConnect().assertFailure())
        assertEquals("Device control has not started.", setup.disconnect().assertFailure())
        assertEquals("Device control has not started.", setup.pair(1234, "123456").assertFailure())
        assertEquals("Device control has not started.", setup.connect(1234).assertFailure())
        assertEquals(AdbSetupState(), setup.state.value)
    }

    @Test
    fun rejectsInvalidPairingAndConnectionInputsWithoutStartingNativeWork() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = AndroidAdbSetup(AdbConnection(context, AdbInputLeases(), dispatcher), dispatcher)
        for (port in listOf(-1, 0, 65536)) {
            assertEquals("Enter a valid pairing port.", setup.pair(port, "123456").assertFailure())
            assertEquals("Enter a valid connection port.", setup.connect(port).assertFailure())
        }
        for (code in listOf("", "12345", "1234567", "12345x", "123 56")) {
            assertEquals("Enter the six-digit pairing code.", setup.pair(1234, code).assertFailure())
        }
        assertFalse(setup.state.value.enabled)
    }

    @Test
    fun disconnectPersistsDisabledStateAndRejectsAnOldEnableRequest() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(context, AdbInputLeases(), dispatcher)
        val setup = AndroidAdbSetup(connection, dispatcher)
        setup.start(context)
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
        setup.enableAutoConnect(previousGeneration).assertSuccess()
        assertFalse(setup.state.value.enabled)
        setup.enableAutoConnect().assertSuccess()
        runCurrent()
        assertTrue(setup.state.value.enabled)
        setup.disconnect().assertSuccess()
        runCurrent()
    }

    @Test
    fun restoresSavedAutoConnectOnlyOnFirstStart() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("adb", Context.MODE_PRIVATE)
        preferences.edit().putBoolean("enabled", true).commit()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setup = AndroidAdbSetup(AdbConnection(context, AdbInputLeases(), dispatcher), dispatcher)
        setup.start(context)
        runCurrent()
        assertTrue(setup.state.value.enabled)
        setup.disconnect().assertSuccess()
        preferences.edit().putBoolean("enabled", true).commit()
        setup.start(context)
        runCurrent()
        assertFalse(setup.state.value.enabled)
        setup.disconnect().assertSuccess()
        runCurrent()
    }
}
