package com.zoffl.android.bot.device

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Process
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.gateway.device.InputRecoveryRecord
import com.zoffl.android.bot.AdbInputMethod
import com.zoffl.android.bot.AdbInputProvider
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
        val session = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        val native = withInput(session) {
            session.requestRecoveryIfIdle("previous/.Keyboard")
            assertEquals(listOf("previous/.Keyboard"), it.switched)
        }
        session.requestRecoveryIfIdle("another/.Keyboard")
        assertEquals(listOf("previous/.Keyboard"), native.switched)
    }

    @Test
    fun recoveryDoesNotReplaceAnUnrelatedKeyboardOrUseAnAbsentPreviousKeyboard() {
        val session = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        var currentIme: String? = null
        var previousIme = "previous/.Keyboard"
        val store = mockk<AdbInputRecoveryStore> {
            every { expectedImeComponent() } returns "bot/.Keyboard"
            coEvery { currentDefaultIme() } answers { Result.Success(currentIme) }
            coEvery { read() } answers { Result.Success(InputRecoveryRecord(previousIme, "")) }
        }
        val provider = AdbInputProvider(session, store, mockDispatchers(dispatcher))
        ShadowBinder.setCallingUid(Process.myUid())
        withInput(session) { native ->
            currentIme = null; provider.call("recover", null, null)
            currentIme = "user/.Keyboard"; provider.call("recover", null, null)
            currentIme = "bot/.Keyboard"; previousIme = ""; provider.call("recover", null, null)
            previousIme = "null"; provider.call("recover", null, null)
            session.requestRecoveryIfIdle("")
            session.requestRecoveryIfIdle("null")
            assertTrue(native.switched.isEmpty())
            previousIme = "previous/.Keyboard"; provider.call("recover", null, null)
            assertEquals(listOf("previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aRejectedKeyboardSwitchDoesNotCrashRecoveryOrPreventAnotherAttempt() {
        val session = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        withInput(session) { native ->
            native.failure = SecurityException("The keyboard is unavailable")
            session.requestRecoveryIfIdle("previous/.Keyboard")
            native.failure = null
            session.requestRecoveryIfIdle("previous/.Keyboard")
            assertEquals(listOf("previous/.Keyboard", "previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aVirtualDisplayKeyboardCannotChangeTheMainKeyboard() {
        val display = ShadowDisplayManager.addDisplay("w320dp-h480dp")
        try {
            val session = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
            withInput(session, display) { native ->
                session.requestRecoveryIfIdle("previous/.Keyboard")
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
