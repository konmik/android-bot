package com.zoffl.android.bot.device

import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Process
import com.zoffl.android.bot.AdbInputMethod
import com.zoffl.android.bot.AdbInputProvider
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.gateway.device.InputRecoveryRecord
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34, 37])
class InputRecoveryBoundaryTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setupMain() { Dispatchers.setMain(dispatcher) }
    @After fun teardownMain() { Dispatchers.resetMain() }

    @Test
    fun recoveryRestoresTheMainKeyboardAndIgnoresADestroyedService() = runTest(dispatcher) {
        val dispatchers = mockDispatchers(dispatcher)
        val gateway = AdbInputGateway(dispatchers)
        val native = withInput(gateway) {
            gateway.recoverKeyboard("previous/.Keyboard")
            assertEquals(listOf("previous/.Keyboard"), it.switched)
        }
        gateway.recoverKeyboard("another/.Keyboard")
        assertEquals(listOf("previous/.Keyboard"), native.switched)
    }

    @Test
    fun recoveryDoesNotReplaceAnUnrelatedKeyboardOrUseAnAbsentPreviousKeyboard() = runTest(dispatcher) {
        val dispatchers = mockDispatchers(dispatcher)
        val gateway = AdbInputGateway(dispatchers)
        var currentIme: String? = null
        var previousIme = "previous/.Keyboard"
        val store = mockk<AdbInputRecoveryStore> {
            every { expectedImeComponent() } returns "bot/.Keyboard"
            coEvery { currentDefaultIme() } answers { Result.Success(currentIme) }
            coEvery { read() } answers { Result.Success(InputRecoveryRecord(previousIme, "")) }
        }
        val session = AdbInputSession(mockAdbConnection(), gateway, store, dispatchers)
        val provider = AdbInputProvider(session, dispatchers)
        ShadowBinder.setCallingUid(Process.myUid())
        withInput(gateway) { native ->
            currentIme = null; provider.call("recover", null, null)
            currentIme = "user/.Keyboard"; provider.call("recover", null, null)
            currentIme = "bot/.Keyboard"; previousIme = ""; provider.call("recover", null, null)
            previousIme = "null"; provider.call("recover", null, null)
            gateway.recoverKeyboard("")
            gateway.recoverKeyboard("null")
            assertTrue(native.switched.isEmpty())
            previousIme = "previous/.Keyboard"; provider.call("recover", null, null)
            assertEquals(listOf("previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aRejectedKeyboardSwitchDoesNotCrashRecoveryOrPreventAnotherAttempt() = runTest(dispatcher) {
        val dispatchers = mockDispatchers(dispatcher)
        val gateway = AdbInputGateway(dispatchers)
        withInput(gateway) { native ->
            native.failure = SecurityException("The keyboard is unavailable")
            assertTrue(gateway.recoverKeyboard("previous/.Keyboard") is Result.Failure)
            native.failure = null
            assertTrue(gateway.recoverKeyboard("previous/.Keyboard") is Result.Success)
            assertEquals(listOf("previous/.Keyboard", "previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aVirtualDisplayKeyboardCannotChangeTheMainKeyboard() = runTest(dispatcher) {
        val display = ShadowDisplayManager.addDisplay("w320dp-h480dp")
        try {
            val dispatchers = mockDispatchers(dispatcher)
            val gateway = AdbInputGateway(dispatchers)
            withInput(gateway, display) { native ->
                gateway.recoverKeyboard("previous/.Keyboard")
                assertTrue(native.switched.isEmpty())
            }
        } finally { ShadowDisplayManager.removeDisplay(display) }
    }

    private suspend fun withInput(
        gateway: AdbInputGateway,
        displayId: Int = 0,
        block: suspend (NativeSwitch) -> Unit,
    ): NativeSwitch {
        val native = NativeSwitch()
        val service = AdbInputMethod(gateway)
        val controller = ServiceController.of(service, Intent()).create()
        try {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ReflectionHelpers.setField(service, "mBase", service.baseContext.createDisplayContext(display))
            mockkObject(service)
            every { service.switchInputMethod(any<String>()) } answers {
                native.switched.add(firstArg())
                native.failure?.let { throw it }
            }
            block(native)
            return native
        } finally { unmockkObject(service); controller.destroy() }
    }

    class NativeSwitch {
        val switched = mutableListOf<String>()
        var failure: RuntimeException? = null
    }
}
