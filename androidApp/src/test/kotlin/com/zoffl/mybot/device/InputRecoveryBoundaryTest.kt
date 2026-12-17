package com.zoffl.mybot.device

import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Process
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.gateway.device.AdbInputRecoveryStore
import com.zoffl.mybot.gateway.device.InputRecoveryRecord
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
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
    fun recoveryRestoresTheMainKeyboardAndIgnoresADestroyedService() {
        val session = AdbInputSession(AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        val native = withInput(session) {
            session.requestRecovery("previous/.Keyboard")
            assertEquals(listOf("previous/.Keyboard"), it.switched)
        }
        session.requestRecovery("another/.Keyboard")
        assertEquals(listOf("previous/.Keyboard"), native.switched)
    }

    @Test
    fun recoveryDoesNotReplaceAnUnrelatedKeyboardOrUseAnAbsentPreviousKeyboard() {
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val session = AdbInputSession(leases, mockDispatchers(dispatcher))
        var currentIme: String? = null
        var previousIme = "previous/.Keyboard"
        val store = mockk<AdbInputRecoveryStore> {
            every { expectedImeComponent() } returns "bot/.Keyboard"
            coEvery { currentDefaultIme() } answers { Result.Success(currentIme) }
            coEvery { read() } answers { Result.Success(InputRecoveryRecord(previousIme, "")) }
        }
        val provider = AdbInputProvider(session, leases, store, mockDispatchers(dispatcher), PreviewSurfaceGateway())
        ShadowBinder.setCallingUid(Process.myUid())
        withInput(session) { native ->
            currentIme = null; provider.call("recover", null, null)
            currentIme = "user/.Keyboard"; provider.call("recover", null, null)
            currentIme = "bot/.Keyboard"; previousIme = ""; provider.call("recover", null, null)
            previousIme = "null"; provider.call("recover", null, null)
            session.requestRecovery("")
            session.requestRecovery("null")
            assertTrue(native.switched.isEmpty())
            previousIme = "previous/.Keyboard"; provider.call("recover", null, null)
            assertEquals(listOf("previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aRejectedKeyboardSwitchDoesNotCrashRecoveryOrPreventAnotherAttempt() {
        val session = AdbInputSession(AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        withInput(session) { native ->
            native.failure = SecurityException("The keyboard is unavailable")
            session.requestRecovery("previous/.Keyboard")
            native.failure = null
            session.requestRecovery("previous/.Keyboard")
            assertEquals(listOf("previous/.Keyboard", "previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aVirtualDisplayKeyboardCannotChangeTheMainKeyboard() {
        val display = ShadowDisplayManager.addDisplay("w320dp-h480dp")
        try {
            val session = AdbInputSession(AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
            withInput(session, display) { native ->
                session.requestRecovery("previous/.Keyboard")
                assertTrue(native.switched.isEmpty())
            }
        } finally { ShadowDisplayManager.removeDisplay(display) }
    }

    private fun withInput(session: AdbInputSession, displayId: Int = 0, block: (NativeSwitch) -> Unit): NativeSwitch {
        val native = NativeSwitch()
        val service = AdbInputMethod(session, AppDispatchers())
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
