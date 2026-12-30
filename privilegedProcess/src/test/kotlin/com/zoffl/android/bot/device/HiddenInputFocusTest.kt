package com.zoffl.android.bot.device

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.Region
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Pair
import android.view.SurfaceControl.Transaction
import android.view.WindowManager
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenInputFocus
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import java.lang.reflect.Array as ReflectArray
import java.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37])
class HiddenInputFocusTest {
    private data class AppliedFocus(val token: IBinder, val name: String, val displayId: Int)

    private val listenerEvents = mutableListOf<String>()
    private val removedDisplays = mutableListOf<Int>()
    private val appliedFocus = mutableListOf<AppliedFocus>()
    private val appliedSyncFlags = mutableListOf<Boolean>()
    private lateinit var windowReplies: ArrayDeque<Any>

    @Before
    fun mockNativeWindowFocusServices() {
        listenerEvents.clear()
        removedDisplays.clear()
        appliedFocus.clear()
        appliedSyncFlags.clear()
        windowReplies = ArrayDeque()

        val listenerClass = Class.forName("android.window.WindowInfosListener")
        mockkStatic(listenerClass.kotlin)
        val nativeGetFinalizer = listenerClass.getDeclaredMethod("nativeGetFinalizer").apply { isAccessible = true }
        val nativeCreate = listenerClass.getDeclaredMethod("nativeCreate", listenerClass).apply { isAccessible = true }
        val nativeRegister = listenerClass.getDeclaredMethod("nativeRegister", Long::class.javaPrimitiveType).apply { isAccessible = true }
        val nativeUnregister = listenerClass.getDeclaredMethod("nativeUnregister", Long::class.javaPrimitiveType).apply { isAccessible = true }
        every { nativeGetFinalizer.invoke(null) } returns 0L
        every { nativeCreate.invoke(null, any(listenerClass.kotlin)) } returns 0L
        every { nativeRegister.invoke(null, any<Long>()) } answers {
            listenerEvents += "register"
            val resultWindows = if (windowReplies.size > 1) windowReplies.removeFirst() else windowReplies.firstOrNull() ?: emptyWindowArray()
            Pair(resultWindows, emptyDisplayInfoArray())
        }
        every { nativeUnregister.invoke(null, any<Long>()) } answers {
            listenerEvents += "unregister"
            Unit
        }

        mockkConstructor(Transaction::class)
        val removeMethod = Transaction::class.java.getMethod("removeCurrentInputFocus", Int::class.javaPrimitiveType)
        val setFocusedMethod = Transaction::class.java.getMethod(
            "setFocusedWindow",
            IBinder::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        val applyMethod = Transaction::class.java.getMethod("apply", Boolean::class.javaPrimitiveType)
        every { removeMethod.invoke(anyConstructed<Transaction>(), any<Int>()) } answers {
            removedDisplays += firstArg<Int>()
            self as Transaction
        }
        every { setFocusedMethod.invoke(anyConstructed<Transaction>(), any<IBinder>(), any<String>(), any<Int>()) } answers {
            appliedFocus += AppliedFocus(firstArg(), secondArg(), thirdArg())
            self as Transaction
        }
        every { applyMethod.invoke(anyConstructed<Transaction>(), any<Boolean>()) } answers {
            appliedSyncFlags += firstArg<Boolean>()
            Unit
        }
        every { anyConstructed<Transaction>().close() } just Runs
    }

    @After
    fun releaseNativeWindowFocusMocks() {
        unmockkStatic(Class.forName("android.window.WindowInfosListener").kotlin)
        unmockkConstructor(Transaction::class)
    }

    @Test
    fun renewKeepsListenerRegisteredAcrossPollsAndAppliesVerifiedTopmostWindow() = runTest {
        val focus = createFocus(StandardTestDispatcher(testScheduler))
        val targetToken = Binder()
        val configClass = Class.forName("android.os.InputConfig")
        val notVisible = configClass.getField("NOT_VISIBLE").getInt(null)
        val notFocusable = configClass.getField("NOT_FOCUSABLE").getInt(null)
        val readyWindows = windowArrayOf(
            windowHandle(7, notVisible, WindowManager.LayoutParams.TYPE_APPLICATION, Binder(), 10123, "com.example.target", "Hidden"),
            windowHandle(7, notFocusable, WindowManager.LayoutParams.TYPE_APPLICATION, null, 10123, "com.example.target", "NoToken"),
            windowHandle(7, 0, WindowManager.LayoutParams.TYPE_APPLICATION, targetToken, 10123, "com.example.target", "com.example.target/Editor"),
        )
        windowReplies.addLast(emptyWindowArray())
        windowReplies.addLast(emptyWindowArray())
        windowReplies.addLast(readyWindows)
        windowReplies.addLast(readyWindows)

        focus.renewDisplayFocus(7, "com.example.target") { Result.Success(Unit) }.assertSuccess()

        assertEquals(listOf("register", "register", "register", "register", "unregister"), listenerEvents)
        assertEquals(listOf(7), removedDisplays)
        assertEquals(1, appliedFocus.size)
        assertSame(targetToken, appliedFocus.single().token)
        assertEquals("com.example.target/Editor", appliedFocus.single().name)
        assertEquals(7, appliedFocus.single().displayId)
        assertEquals(listOf(true, true), appliedSyncFlags)
    }

    @Test
    fun renewHandlesNullNameChangedTokenTimeoutAndErrors() = runTest {
        val focus = createFocus(StandardTestDispatcher(testScheduler))
        val targetToken = Binder()
        val nullNameWindows = windowArrayOf(
            windowHandle(7, 0, WindowManager.LayoutParams.TYPE_APPLICATION, targetToken, 10123, "com.example.target", null),
        )
        windowReplies.addLast(nullNameWindows)
        windowReplies.addLast(nullNameWindows)
        windowReplies.addLast(nullNameWindows)

        focus.renewDisplayFocus(7, "com.example.target") { Result.Success(Unit) }.assertSuccess()
        assertEquals("", appliedFocus.single().name)

        appliedFocus.clear()
        windowReplies.clear()
        windowReplies.addLast(emptyWindowArray())
        windowReplies.addLast(nullNameWindows)
        windowReplies.addLast(
            windowArrayOf(
                windowHandle(7, 0, WindowManager.LayoutParams.TYPE_APPLICATION, Binder(), 10123, "com.example.target", "Changed"),
            ),
        )
        assertEquals(
            "focus_unavailable",
            focus.renewDisplayFocus(7, "com.example.target") { Result.Success(Unit) }.assertFailure().code,
        )
        assertTrue(appliedFocus.isEmpty())

        windowReplies.clear()
        windowReplies.addLast(emptyWindowArray())
        var polls = 0
        assertEquals(
            "focus_unavailable",
            focus.renewDisplayFocus(7, "com.example.target") {
                if (++polls > 1) ShadowSystemClock.advanceBy(Duration.ofMillis(2100))
                Result.Success(Unit)
            }.assertFailure().code,
        )
        assertEquals(
            "user_takeover",
            focus.renewDisplayFocus(7, "com.example.target") {
                Result.Failure(DeviceError("user_takeover", "user_takeover"))
            }.assertFailure().code,
        )
        assertEquals(
            "focus_unavailable",
            focus.renewDisplayFocus(7, "com.example.missing") { Result.Success(Unit) }.assertFailure().code,
        )
        assertTrue(SystemClock.uptimeMillis() >= 0L)
    }

    private fun createFocus(dispatcher: CoroutineDispatcher): HiddenInputFocus {
        val packageManager = mockk<PackageManager> {
            every { getApplicationInfo("com.example.target", 0) } returns ApplicationInfo().apply {
                packageName = "com.example.target"
                uid = 10123
            }
            every { getApplicationInfo("com.example.missing", 0) } throws PackageManager.NameNotFoundException("com.example.missing")
        }
        val context = mockk<Context> {
            every { this@mockk.packageManager } returns packageManager
        }
        return HiddenInputFocus(context, mockDispatchers(dispatcher))
    }

    private fun emptyWindowArray(): Any = ReflectArray.newInstance(Class.forName("android.view.InputWindowHandle"), 0)

    private fun emptyDisplayInfoArray(): Any =
        ReflectArray.newInstance(Class.forName($$"android.window.WindowInfosListener$DisplayInfo"), 0)

    private fun windowArrayOf(vararg handles: Any): Any {
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val array = ReflectArray.newInstance(windowClass, handles.size)
        for (index in handles.indices) ReflectArray.set(array, index, handles[index])
        return array
    }

    private fun windowHandle(
        displayId: Int,
        inputConfig: Int,
        layoutParamsType: Int,
        token: IBinder?,
        ownerUid: Int,
        packageName: String?,
        name: String?,
    ): Any {
        val windowClass = Class.forName("android.view.InputWindowHandle")
        val handle = windowClass.getConstructor().newInstance()
        windowClass.getField("displayId").setInt(handle, displayId)
        windowClass.getField("inputConfig").setInt(handle, inputConfig)
        windowClass.getField("layoutParamsType").setInt(handle, layoutParamsType)
        windowClass.getField("token").set(handle, token)
        windowClass.getField("ownerUid").setInt(handle, ownerUid)
        windowClass.getField("packageName").set(handle, packageName)
        windowClass.getField("name").set(handle, name)
        windowClass.getField("frame").set(handle, Rect(0, 0, 100, 100))
        windowClass.getField("touchableRegion").set(handle, Region())
        windowClass.getField("transform").set(handle, Matrix())
        return handle
    }
}
