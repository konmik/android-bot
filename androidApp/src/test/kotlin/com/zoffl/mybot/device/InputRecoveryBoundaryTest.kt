package com.zoffl.mybot.device

import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.inputmethodservice.InputMethodService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34, 37],
    shadows = [InputRecoveryBoundaryTest.NativeSwitch::class])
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

    @IgnorableReturnValue
    private fun withInput(session: AdbInputSession, displayId: Int = 0, block: (NativeSwitch) -> Unit): NativeSwitch {
        val service = AdbInputMethod(session)
        val controller = ServiceController.of(service, Intent()).create()
        val native = Shadow.extract<NativeSwitch>(service)
        try {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ReflectionHelpers.setField(service, "mBase", service.baseContext.createDisplayContext(display))
            block(native)
            return native
        } finally { controller.destroy() }
    }

    @Implements(InputMethodService::class)
    class NativeSwitch : ShadowService() {
        val switched = mutableListOf<String>()
        var failure: RuntimeException? = null
        @Implementation
        fun switchInputMethod(id: String) {
            switched.add(id)
            failure?.let { throw it }
        }
    }
}
