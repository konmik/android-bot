package com.zoffl.mybot.device

import android.app.ActivityManager
import android.app.Application
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.IInterface
import android.os.Process
import android.view.Display
import android.view.InputEvent
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowInputManagerGlobal
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowServiceManager
import com.zoffl.mybot.gateway.device.ScreenUnlock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = ScreenUnlockNativeBoundaryTest.NativeApplication::class,
    shadows = [ScreenUnlockNativeBoundaryTest.NativeActivityManager::class])
class ScreenUnlockNativeBoundaryTest {
    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication
    private val display get() = app.getSystemService(DisplayManager::class.java).getDisplay(0)

    @Before
    fun provideTheNativeShellServices() {
        ShadowProcess.setUid(2000)
        shadowOf(display).setState(Display.STATE_ON)
        app.bind("trust", "android.app.trust.ITrustManager") { method, _ ->
            when (method) {
                "isDeviceLocked" -> false
                else -> throw AssertionError("Unexpected trust operation $method")
            }
        }
        app.bind("window", "android.view.IWindowManager") { method, _ ->
            when (method) {
                "isKeyguardLocked" -> false
                else -> throw AssertionError("Unexpected window operation $method")
            }
        }
        ShadowInputManagerGlobal.reset()
        app.bind("input", "android.hardware.input.IInputManager") { method, arguments ->
            when (method) {
                "injectInputEvent" -> { app.injected.add(arguments[0] as InputEvent); true }
                "registerInputDevicesChangedListener" -> null
                "getInputDeviceIds" -> intArrayOf()
                else -> throw AssertionError("Unexpected input operation $method")
            }
        }
    }

    @Test
    fun anAlreadyUnlockedPhoneAcceptsTheRequestWithoutInjectingInputAndErasesCredentials() {
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean())
        unlocker.unlock("Pin", secret).assertSuccess()
        assertEquals("validation", unlocker.stage())
        assertArrayEquals(CharArray(4), secret)
        assertEquals(Display.STATE_ON, display.state)
        assertTrue(app.injected.isEmpty())
    }

    @Test
    fun anotherForegroundUserIsRejectedBeforeAutomationOrWake() {
        shadowOf(display).setState(Display.STATE_OFF)
        app.currentUser = Process.myUid() / 100000 + 1
        val unlocker = ScreenUnlock(app, AtomicBoolean())
        assertEquals("screen_unlock_failed", unlocker.unlock("None", CharArray(0)).assertFailure().code)
        assertEquals("validation", unlocker.stage())
        assertEquals(Display.STATE_OFF, display.state)
        assertTrue(app.injected.isEmpty())
    }

    class NativeApplication : Application() {
        var currentUser = 0
        val injected = mutableListOf<InputEvent>()
        val activities: Any by lazy {
            val type = Class.forName("android.app.IActivityManager")
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
                when (method.name) {
                    "getCurrentUser" -> Class.forName("android.content.pm.UserInfo")
                        .getConstructor(Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
                        .newInstance(currentUser, "Current user", 0)
                    else -> throw AssertionError("Unexpected activity operation ${method.name}")
                }
            }
        }

        fun bind(name: String, descriptor: String, reply: (String, List<Any?>) -> Any?) {
            val type = Class.forName(descriptor).asSubclass(IInterface::class.java)
            val binder = Binder()
            val owner = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
                if (method.name == "asBinder") binder else reply(method.name, arguments?.toList().orEmpty())
            } as IInterface
            binder.attachInterface(owner, descriptor)
            ShadowServiceManager.addBinderService(name, type, owner)
        }
    }

    @Implements(ActivityManager::class)
    class NativeActivityManager {
        companion object {
            @JvmStatic
            @Implementation
            fun getService(): Any = (RuntimeEnvironment.getApplication() as NativeApplication).activities
        }
    }
}
