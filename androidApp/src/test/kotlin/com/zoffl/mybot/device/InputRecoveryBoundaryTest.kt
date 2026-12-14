package com.zoffl.mybot.device

import com.zoffl.mybot.service.device.AdbInputMethod

import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.every
import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.util.ReflectionHelpers
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34, 37])
class InputRecoveryBoundaryTest {
    @Test
    fun recoveryRestoresTheMainKeyboardAndIgnoresADestroyedService() {
        val session = AdbInputSession(AdbInputLeases())
        val native = withInput(session) {
            session.recover("previous/.Keyboard", "bot/.Keyboard", "bot/.Keyboard")
            assertEquals(listOf("previous/.Keyboard"), it.switched)
        }
        session.recover("another/.Keyboard", "bot/.Keyboard", "bot/.Keyboard")
        assertEquals(listOf("previous/.Keyboard"), native.switched)
    }

    @Test
    fun recoveryDoesNotReplaceAnUnrelatedKeyboardOrUseAnAbsentPreviousKeyboard() {
        val session = AdbInputSession(AdbInputLeases())
        withInput(session) { native ->
            session.recover("previous/.Keyboard", null, "bot/.Keyboard")
            session.recover("previous/.Keyboard", "user/.Keyboard", "bot/.Keyboard")
            session.recover("", "bot/.Keyboard", "bot/.Keyboard")
            session.recover("null", "bot/.Keyboard", "bot/.Keyboard")
            assertTrue(native.switched.isEmpty())
            session.recover("previous/.Keyboard", "bot/.Keyboard", "bot/.Keyboard")
            assertEquals(listOf("previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aRejectedKeyboardSwitchDoesNotCrashRecoveryOrPreventAnotherAttempt() {
        val session = AdbInputSession(AdbInputLeases())
        withInput(session) { native ->
            native.failure = SecurityException("The keyboard is unavailable")
            session.recover("previous/.Keyboard", "bot/.Keyboard", "bot/.Keyboard")
            native.failure = null
            session.recover("previous/.Keyboard", "bot/.Keyboard", "bot/.Keyboard")
            assertEquals(listOf("previous/.Keyboard", "previous/.Keyboard"), native.switched)
        }
    }

    @Test
    fun aVirtualDisplayKeyboardCannotChangeTheMainKeyboard() {
        val display = ShadowDisplayManager.addDisplay("w320dp-h480dp")
        try {
            val session = AdbInputSession(AdbInputLeases())
            withInput(session, display) { native ->
                session.recover("previous/.Keyboard", "bot/.Keyboard", "bot/.Keyboard")
                assertTrue(native.switched.isEmpty())
            }
        } finally { ShadowDisplayManager.removeDisplay(display) }
    }

    private fun withInput(session: AdbInputSession, displayId: Int = 0, block: (NativeSwitch) -> Unit): NativeSwitch {
        val native = NativeSwitch()
        val service = AdbInputMethod(session)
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
