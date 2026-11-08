package com.zoffl.mybot.device

import io.mockk.unmockkStatic
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import android.app.ActivityManager
import android.app.Application
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.IInterface
import android.os.Process
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityNodeInfo
import java.util.IdentityHashMap
import java.time.Duration
import android.view.Display
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowInputManagerGlobal
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowServiceManager
import org.robolectric.util.ReflectionHelpers
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.ScreenUnlock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = ScreenUnlockOrchestrationTest.NativeApplication::class)
class ScreenUnlockOrchestrationTest {
    private val binderServices = ReflectionHelpers.getStaticField<MutableMap<String, Any>>(
        ShadowServiceManager::class.java, "binderServices")
    private val originalServices = listOf("trust", "window", "input").associateWith { binderServices.getValue(it) }

    @Before
    fun mockNativeServiceAccess() {
        mockkStatic(AccessibilityNodeInfo::class)
        every { AccessibilityNodeInfo.obtain(any<AccessibilityNodeInfo>()) } answers { firstArg() }
        mockkConstructor(UiAutomation::class)
        every { anyConstructed<UiAutomation>()["connectWithTimeout"](any<Int>(), any<Long>()) } answers {
            app.connected++
            app.connectionFailure?.let { throw it }
        }
        every { anyConstructed<UiAutomation>().serviceInfo } answers { app.serviceInfo }
        every { anyConstructed<UiAutomation>().serviceInfo = any<AccessibilityServiceInfo>() } answers {
            app.serviceInfo.flags = firstArg<AccessibilityServiceInfo>().flags
        }
        every { anyConstructed<UiAutomation>().windows } answers { app.windows }
        every { anyConstructed<UiAutomation>().clearCache() } returns true
        every { anyConstructed<UiAutomation>()["disconnect"]() } answers {
            app.disconnected++
            app.disconnectFailure?.let { throw it }
        }
        val activities = app.activities
        mockNativeStatic("android.app.ActivityManager", "getService") { activities }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(AccessibilityNodeInfo::class)
        unmockkConstructor(UiAutomation::class)
        mockedNodes.forEach { unmockkObject(it) }
        unmockkStatic(Class.forName("android.app.ActivityManager").kotlin)
        binderServices.putAll(originalServices)
        ReflectionHelpers.setStaticField(Class.forName("android.view.WindowManagerGlobal"), "sWindowManagerService", null)
        ShadowInputManagerGlobal.reset()
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication
    private val display get() = app.getSystemService(DisplayManager::class.java).getDisplay(0)

    @Before
    fun provideTheNativeShellServices() {
        ShadowProcess.setUid(2000)
        shadowOf(display).setState(Display.STATE_ON)
        app.bind("trust", "android.app.trust.ITrustManager", setOf("isDeviceLocked")) { method, _ ->
            when (method) {
                "isDeviceLocked" -> app.deviceLocked
                else -> throw AssertionError("Unexpected trust operation $method")
            }
        }
        app.bind("window", "android.view.IWindowManager", setOf("isKeyguardLocked", "hasNavigationBar")) { method, _ ->
            when (method) {
                "isKeyguardLocked" -> app.keyguardLocked
                "hasNavigationBar" -> true
                else -> throw AssertionError("Unexpected window operation $method")
            }
        }
        ShadowInputManagerGlobal.reset()
        app.bind("input", "android.hardware.input.IInputManager", setOf("injectInputEvent", "injectInputEventToTarget", "registerInputDevicesChangedListener", "getInputDeviceIds", "getVelocityTrackerStrategy")) { method, arguments ->
            when (method) {
                "injectInputEvent", "injectInputEventToTarget" -> {
                    when (val event = arguments[0]) {
                        is MotionEvent -> {
                            app.motionActions.add(event.action)
                            if (event.action == MotionEvent.ACTION_UP && app.unlockOnSwipe) app.keyguardLocked = false
                        }
                        is KeyEvent -> {
                            app.keyCodes.add(event.keyCode)
                            app.keyEvents.add(event.keyCode to event.action)
                            if (event.action == KeyEvent.ACTION_DOWN) app.credentialNode?.let { field ->
                                when (event.keyCode) {
                                    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> field.text = field.text.toString() + ('0' + event.keyCode - KeyEvent.KEYCODE_0)
                                    KeyEvent.KEYCODE_DEL -> field.text = field.text.toString().dropLast(1)
                                    KeyEvent.KEYCODE_ENTER -> {
                                        app.keyguardLocked = false
                                        app.deviceLocked = false
                                    }
                                }
                            }
                            if (event.keyCode == KeyEvent.KEYCODE_WAKEUP) {
                                if (event.action == KeyEvent.ACTION_UP && app.rejectWakeRelease) {
                                    app.rejectWakeRelease = false
                                    return@bind false
                                }
                                if (app.wakeOnInput) shadowOf(display).setState(Display.STATE_ON)
                            }
                            app.keyInjected?.invoke(event)
                            if (!app.keyAccepted(event)) return@bind false
                        }
                    }
                    true
                }
                "registerInputDevicesChangedListener" -> null
                "getInputDeviceIds" -> intArrayOf()
                "getVelocityTrackerStrategy" -> null
                else -> throw AssertionError("Unexpected input operation $method")
            }
        }
    }

    @Test
    fun nativeDismissalUnlocksWithoutInjectingASecondGestureAndReleasesAutomation() {
        var dismissals = 0
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
dismissals++
            app.keyguardLocked = false
            Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers {
val it = arg<Long>(0)
ShadowSystemClock.advanceBy(Duration.ofMillis(it))
} })
        unlocker.unlock("None", CharArray(0)).assertSuccess()
        assertEquals(1, dismissals)
        assertTrue(app.motionActions.isEmpty())
        assertTrue(app.keyCodes.isEmpty())
        assertEquals(1, app.connected)
        assertEquals(1, app.disconnected)
    }

    @Test
    fun anUnlockedCredentiallessKeyguardCanBeDismissedByItsNativeSwipe() {
        var dismissals = 0
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
dismissals++
            Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers {
val it = arg<Long>(0)
ShadowSystemClock.advanceBy(Duration.ofMillis(it))
} })
        unlocker.unlock("None", CharArray(0)).assertSuccess()
        assertEquals(1, dismissals)
        assertEquals(MotionEvent.ACTION_DOWN, app.motionActions.first())
        assertEquals(MotionEvent.ACTION_UP, app.motionActions.last())
        assertTrue(app.keyCodes.isEmpty())
        assertEquals(1, app.connected)
        assertEquals(1, app.disconnected)
        assertEquals("credential_surface", unlocker.stage())
    }

    @Test
    fun credentialsAreNeverEnteredForAnotherAndroidUser() {
        app.currentUser = 10
        val secret = "1234".toCharArray()
        ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
throw AssertionError("Unexpected dismissal")
} })
            .unlock("Pin", secret).assertFailure()
        assertTrue(secret.all { it == '\u0000' })
        assertTrue(app.keyCodes.isEmpty())
        assertTrue(app.motionActions.isEmpty())
        assertEquals(0, app.connected)
    }

    @Test
    fun failedNativeDismissalReleasesAutomationWithoutSendingInput() {
        val expected = DeviceError("native_dismissal_failed", "Unavailable")
        val secret = CharArray(0)
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Failure(expected)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
            .unlock("None", secret)
        assertEquals(expected, result.assertFailure())
        assertTrue(app.keyCodes.isEmpty())
        assertTrue(app.motionActions.isEmpty())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun credentiallessUnlockRefusesASecureLockThatAppearsDuringDismissal() {
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
app.deviceLocked = true
            Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } }).unlock("None", CharArray(0))
        assertEquals("screen_unlock_failed", result.assertFailure().code)
        assertTrue(app.motionActions.isEmpty())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aSleepingDeviceReceivesACompleteWakeKeyBeforeUnlocking() {
        shadowOf(display).setState(Display.STATE_OFF)
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
app.keyguardLocked = false
            Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        unlocker.unlock("None", CharArray(0)).assertSuccess()
        assertEquals(listOf(KeyEvent.KEYCODE_WAKEUP to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_WAKEUP to KeyEvent.ACTION_UP), app.keyEvents)
        assertEquals(1, app.disconnected)
    }

    @Test
    fun rejectedWakeReleaseIsRetriedDuringCleanup() {
        shadowOf(display).setState(Display.STATE_OFF)
        app.rejectWakeRelease = true
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
throw AssertionError("Unexpected dismissal")
} },
            pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } }).unlock("None", CharArray(0))
        result.assertFailure()
        assertEquals(listOf(KeyEvent.KEYCODE_WAKEUP to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_WAKEUP to KeyEvent.ACTION_UP,
            KeyEvent.KEYCODE_WAKEUP to KeyEvent.ACTION_UP), app.keyEvents)
        assertTrue(app.motionActions.isEmpty())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aDeviceThatNeverWakesStopsWithoutSendingCredentials() {
        shadowOf(display).setState(Display.STATE_OFF)
        app.wakeOnInput = false
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
throw AssertionError("Unexpected dismissal")
} },
            pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        unlocker.unlock("Pin", secret).assertFailure()
        assertTrue(secret.all { it == '\u0000' })
        assertTrue(app.keyCodes.all { it == KeyEvent.KEYCODE_WAKEUP })
        assertTrue(app.motionActions.isEmpty())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun missingVerifiedCredentialSurfaceTimesOutWithoutEnteringThePin() {
        app.deviceLocked = true
        app.unlockOnSwipe = false
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        unlocker.unlock("Pin", secret).assertFailure()
        assertTrue(secret.all { it == '\u0000' })
        assertTrue(app.keyCodes.isEmpty())
        assertEquals(MotionEvent.ACTION_UP, app.motionActions.last())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun anExternalUnlockWhileWaitingForTheCredentialSurfaceDoesNotTypeThePin() {
        app.deviceLocked = true
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers {
val it = arg<Long>(0)
advanceClock(it)
            if (app.motionActions.lastOrNull() == MotionEvent.ACTION_UP) app.deviceLocked = false
} })
        unlocker.unlock("Pin", secret).assertSuccess()
        assertTrue(secret.all { it == '\u0000' })
        assertTrue(app.keyCodes.isEmpty())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aVerifiedSystemUiBouncerClearsOldInputAndEntersThePin() {
        val field = credentialSurface()
        field.text = "56"
        app.credentialNode = field
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        unlocker.unlock("Pin", secret).assertSuccess()
        assertEquals("1234", field.text.toString())
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(1, app.disconnected)
    }

    @Test
    fun anApplicationCannotImpersonateTheSystemUiCredentialSurface() {
        credentialSurface(packageName = "com.example.application").let(::refusesCredentialInput)
    }

    @Test
    fun aCredentialSurfaceOnAnotherDisplayDoesNotReceiveThePin() {
        credentialSurface(displayId = 4).let(::refusesCredentialInput)
    }

    @Test
    fun anUnfocusedSystemUiWindowDoesNotReceiveThePin() {
        credentialSurface(focused = false).let(::refusesCredentialInput)
    }

    @Test
    fun aPasswordFieldWithoutTheNativePinIdDoesNotReceiveThePin() {
        credentialSurface().apply { viewIdResourceName = "com.android.systemui:id/ordinary_field" }.let(::refusesCredentialInput)
    }

    @Test
    fun aDisabledCredentialFieldDoesNotReceiveThePin() {
        credentialSurface().apply { isEnabled = false }.let(::refusesCredentialInput)
    }

    @Test
    fun aComposePinFieldCanUnlockWhenNativeViewIdSearchFindsNothing() {
        val field = credentialSurface()
        app.credentialNode = field
        val secret = "1234".toCharArray()
        ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } returns Result.Success(Unit) },
            pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
            .unlock("Pin", secret).assertSuccess()
        assertEquals("1234", field.text.toString())
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_UP), app.keyEvents.filter { it.first == KeyEvent.KEYCODE_ENTER })
    }

    @Test
    fun aNonPasswordFieldDoesNotReceiveThePin() {
        credentialSurface().apply { isPassword = false }.let(::refusesCredentialInput)
    }

    @Test
    fun anInvisibleCredentialFieldDoesNotReceiveThePin() {
        credentialSurface().apply { isVisibleToUser = false }.let(::refusesCredentialInput)
    }

    @Test
    fun aWindowWhoseRootIsUnavailableDoesNotReceiveThePin() {
        val field = credentialSurface()
        shadowOf(app.windows.single()).setRoot(null)
        refusesCredentialInput(field)
    }

    @Test
    fun aWindowWithoutAnIdentifiedPackageDoesNotReceiveThePin() {
        credentialSurface(packageName = null).let(::refusesCredentialInput)
    }

    @Test
    fun aPasswordEntryCannotReceiveAPin() {
        credentialSurface(kind = "Password").let(::refusesCredentialInput)
    }

    @Test
    fun aVerifiedPasswordFieldUsesEnterWithoutRequiringThePinButton() {
        val field = credentialSurface(kind = "Password")
        app.credentialNode = field
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        unlocker.unlock("Password", secret).assertSuccess()
        assertEquals("1234", field.text.toString())
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_UP), app.keyEvents.filter { it.first == KeyEvent.KEYCODE_ENTER })
        assertEquals(1, app.disconnected)
    }

    @Test
    fun pinConfirmationReadsFreshTextAfterTheInjectedDigits() {
        val field = credentialSurface()
        app.credentialNode = field
        var actual = ""
        var snapshot = ""
        app.keyInjected = { event ->
            if (event.keyCode == KeyEvent.KEYCODE_4 && event.action == KeyEvent.ACTION_UP) {
                actual = field.text.toString()
                every { field.text } answers { snapshot }
                every { anyConstructed<UiAutomation>().clearCache() } answers { snapshot = actual; true }
                every { field.refresh() } answers { snapshot = actual; true }
            }
        }
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> {
            every { this@mockk.invoke() } returns Result.Success(Unit)
        }, pause = mockk<(Long) -> Unit> {
            every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) }
        })
        unlocker.unlock("Pin", secret).assertSuccess()
        assertEquals("1234", field.text.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_UP), app.keyEvents.filter { it.first == KeyEvent.KEYCODE_ENTER })
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun pinConfirmationWaitsForAVisibleEnabledNativeButton() {
        val enter = node().apply {
            viewIdResourceName = "com.android.systemui:id/key_enter"
            isVisibleToUser = false
            isEnabled = false
        }
        val field = credentialSurface(confirmation = enter)
        app.credentialNode = field
        var waits = 0
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers {
val it = arg<Long>(0)
advanceClock(it)
            if (it == 35L) {
                assertTrue(app.keyCodes.none { code -> code == KeyEvent.KEYCODE_ENTER })
                waits++
                if (waits == 1) enter.isVisibleToUser = true else enter.isEnabled = true
            }
} })
        unlocker.unlock("Pin", secret).assertSuccess()
        assertEquals(2, waits)
        assertEquals("1234", field.text.toString())
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(listOf(KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_ENTER to KeyEvent.ACTION_UP), app.keyEvents.filter { it.first == KeyEvent.KEYCODE_ENTER })
        assertEquals(1, app.disconnected)
    }

    @Test
    fun credentiallessUnlockWaitsForTheNativeKeyguardToDisappearAfterItsSwipe() {
        app.unlockOnSwipe = false
        var waits = 0
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers {
val it = arg<Long>(0)
advanceClock(it)
            if (it == 50L && app.motionActions.lastOrNull() == MotionEvent.ACTION_UP) {
                waits++
                app.keyguardLocked = false
            }
} })
        unlocker.unlock("None", CharArray(0)).assertSuccess()
        assertEquals(1, waits)
        assertTrue(app.keyCodes.isEmpty())
        assertEquals(MotionEvent.ACTION_UP, app.motionActions.last())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun credentiallessUnlockStopsIfASecureLockAppearsWhileWaitingAfterItsSwipe() {
        app.unlockOnSwipe = false
        var waits = 0
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers {
val it = arg<Long>(0)
advanceClock(it)
            if (it == 50L && app.motionActions.lastOrNull() == MotionEvent.ACTION_UP) {
                waits++
                app.deviceLocked = true
            }
} })
        assertEquals("screen_unlock_failed", unlocker.unlock("None", CharArray(0)).assertFailure().code)
        assertEquals(1, waits)
        assertTrue(app.keyCodes.isEmpty())
        assertEquals(MotionEvent.ACTION_UP, app.motionActions.last())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aCredentialSurfaceLostWhileClearingOldInputNeverReceivesTheSecret() {
        val field = credentialSurface().apply { text = "56" }
        app.credentialNode = field
        app.keyInjected = { event ->
            if (event.keyCode == KeyEvent.KEYCODE_DEL && event.action == KeyEvent.ACTION_UP) app.windows = emptyList()
        }
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
        assertEquals("5", field.text.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_DEL to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_DEL to KeyEvent.ACTION_UP), app.keyEvents)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals("clear_field", unlocker.stage())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aCredentialWindowThatLosesFocusStopsFurtherSecretInputAndReleasesTheHeldKey() {
        val field = credentialSurface()
        app.credentialNode = field
        app.keyInjected = { event ->
            if (event.keyCode == KeyEvent.KEYCODE_1 && event.action == KeyEvent.ACTION_DOWN) shadowOf(app.windows.single()).setFocused(false)
        }
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
        assertEquals("1", field.text.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_1 to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_1 to KeyEvent.ACTION_UP), app.keyEvents)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals("credential_input", unlocker.stage())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun nativeAutoConfirmationReleasesTheFinalHeldKeyWithoutSendingEnter() {
        val field = credentialSurface()
        app.credentialNode = field
        app.keyInjected = { event ->
            if (event.action == KeyEvent.ACTION_DOWN && field.text.length == 4) {
                app.deviceLocked = false
                app.keyguardLocked = false
            }
        }
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
        unlocker.unlock("Pin", secret).assertSuccess()
        assertEquals("1234", field.text.toString())
        assertEquals(listOf(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4)
            .flatMap { listOf(it to KeyEvent.ACTION_DOWN, it to KeyEvent.ACTION_UP) }, app.keyEvents)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals("credential_input", unlocker.stage())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aRejectedCleanupReleaseCannotReportASuccessfulUnlock() {
        val field = credentialSurface()
        app.credentialNode = field
        app.keyInjected = { event ->
            if (event.action == KeyEvent.ACTION_DOWN && field.text.length == 4) {
                app.deviceLocked = false
                app.keyguardLocked = false
            }
        }
        app.keyAccepted = { it.keyCode != KeyEvent.KEYCODE_4 || it.action != KeyEvent.ACTION_UP }
        val secret = "1234".toCharArray()
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
            .unlock("Pin", secret)
        assertEquals("screen_unlock_failed", result.assertFailure().code)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(KeyEvent.KEYCODE_4 to KeyEvent.ACTION_UP, app.keyEvents.last())
        assertTrue(app.keyCodes.none { it == KeyEvent.KEYCODE_ENTER })
        assertEquals(1, app.disconnected)
    }

    @Test
    fun aNativeCleanupExceptionCannotReportASuccessfulUnlock() {
        val field = credentialSurface()
        app.credentialNode = field
        app.keyInjected = { event ->
            if (event.action == KeyEvent.ACTION_DOWN && field.text.length == 4) {
                app.deviceLocked = false
                app.keyguardLocked = false
            }
            if (event.keyCode == KeyEvent.KEYCODE_4 && event.action == KeyEvent.ACTION_UP) {
                throw SecurityException("Native input access was revoked")
            }
        }
        val secret = "1234".toCharArray()
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
            .unlock("Pin", secret)
        assertEquals("screen_unlock_failed", result.assertFailure().code)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(KeyEvent.KEYCODE_4 to KeyEvent.ACTION_UP, app.keyEvents.last())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun failedAutomationCleanupIsReportedAfterTheKeyguardDisappears() {
        app.disconnectFailure = SecurityException("Automation cleanup was denied")
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
app.keyguardLocked = false
            Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } }).unlock("None", CharArray(0))
        assertEquals("screen_unlock_failed", result.assertFailure().code)
        assertTrue(app.keyCodes.isEmpty())
        assertTrue(app.motionActions.isEmpty())
        assertEquals(1, app.disconnected)
    }

    @Test
    fun failedAutomationConnectionDoesNotEnterTheCredential() {
        app.connectionFailure = SecurityException("Automation access was denied")
        app.deviceLocked = true
        val secret = "1234".toCharArray()
        val result = ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
throw AssertionError("Unexpected dismissal")
} },
            pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } }).unlock("Pin", secret)
        assertEquals("screen_unlock_failed", result.assertFailure().code)
        assertTrue(secret.all { it == '\u0000' })
        assertTrue(app.keyCodes.isEmpty())
        assertTrue(app.motionActions.isEmpty())
        assertEquals(0, app.disconnected)
    }

    private fun refusesCredentialInput(field: AccessibilityNodeInfo) {
        val secret = "1234".toCharArray()
        ScreenUnlock(app, AtomicBoolean(), dismiss = mockk<() -> Result<Unit, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Unit)
} }, pause = mockk<(Long) -> Unit> { every { this@mockk.invoke(any<Long>()) } answers { advanceClock(firstArg()) } })
            .unlock("Pin", secret).assertFailure()
        assertEquals("", field.text.toString())
        assertTrue(app.keyCodes.isEmpty())
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(1, app.disconnected)
    }

    private fun credentialSurface(
        kind: String = "Pin",
        packageName: String? = "com.android.systemui",
        confirmation: AccessibilityNodeInfo? = null,
        displayId: Int = 0,
        focused: Boolean = true,
    ): AccessibilityNodeInfo {
        app.deviceLocked = true
        app.unlockOnSwipe = false
        val root = node().apply {
            this.packageName = packageName
            viewIdResourceName = "com.android.systemui:id/scene_window_root"
        }
        val bouncer = node().apply { viewIdResourceName = "element:BouncerContent" }
        val credential = node().apply { viewIdResourceName = "com.android.systemui:id/pin_pad_grid" }
        val field = node().apply {
            viewIdResourceName = "com.android.systemui:id/" + if (kind == "Pin") "pinEntry" else "passwordEntry"
            isFocused = false
            isPassword = true
            isVisibleToUser = true
            isEnabled = true
            text = ""
        }
        val enter = confirmation ?: node().apply {
            viewIdResourceName = "com.android.systemui:id/key_enter"
            isVisibleToUser = true
            isEnabled = true
        }
        addChild(root, bouncer)
        addChild(bouncer, credential)
        addChild(bouncer, field)
        if (kind == "Pin") addChild(credential, enter)
        val window = AccessibilityWindowInfo.obtain()
        shadowOf(window).setRoot(root)
        shadowOf(window).setFocused(focused)
        shadowOf(window).setDisplayId(displayId)
        app.windows = listOf(window)
        return field
    }

    private val mockedNodes = mutableListOf<AccessibilityNodeInfo>()
    private val parents = IdentityHashMap<AccessibilityNodeInfo, AccessibilityNodeInfo>()
    private val children = IdentityHashMap<AccessibilityNodeInfo, MutableList<AccessibilityNodeInfo>>()

    private fun addChild(parent: AccessibilityNodeInfo, child: AccessibilityNodeInfo) {
        children.getValue(parent).add(child)
        parents[child] = parent
    }

    private fun node(): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().also { node ->
        mockkObject(node)
        mockedNodes.add(node)
        children[node] = mutableListOf()
        every { node.parent } answers { parents[node] }
        every { node.childCount } answers { children.getValue(node).size }
        every { node.getChild(any()) } answers { children.getValue(node)[firstArg()] }
        every { node.findAccessibilityNodeInfosByViewId(any<String>()) } returns emptyList()
    }

    private fun advanceClock(millis: Long) { ShadowSystemClock.advanceBy(Duration.ofMillis(millis)) }

    class NativeApplication : Application() {
        var windows = emptyList<AccessibilityWindowInfo>()
        var credentialNode: AccessibilityNodeInfo? = null
        var keyInjected: ((KeyEvent) -> Unit)? = null
        var keyAccepted: (KeyEvent) -> Boolean = { true }
        var connectionFailure: RuntimeException? = null
        var disconnectFailure: RuntimeException? = null
        var currentUser = 0
        var keyguardLocked = true
        var deviceLocked = false
        var unlockOnSwipe = true
        var wakeOnInput = true
        var rejectWakeRelease = false
        val keyEvents = mutableListOf<Pair<Int, Int>>()
        var connected = 0
        var disconnected = 0
        val serviceInfo = AccessibilityServiceInfo()
        val motionActions = mutableListOf<Int>()
        val keyCodes = mutableListOf<Int>()
        val activities: Any by lazy {
            val type = Class.forName("android.app.IActivityManager")
            mockNativeService(type, setOf("getCurrentUser")) { method, _ ->
                when (method.name) {
                    "getCurrentUser" -> Class.forName("android.content.pm.UserInfo")
                        .getConstructor(Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
                        .newInstance(currentUser, "Current user", 0)
                    else -> throw AssertionError("Unexpected activity operation ${method.name}")
                }
            }
        }

        fun bind(name: String, descriptor: String, methods: Set<String>, reply: (String, List<Any?>) -> Any?) {
            val type = Class.forName(descriptor).asSubclass(IInterface::class.java)
            val binder = Binder()
            val owner = mockNativeService(type, methods + "asBinder") { method, arguments ->
                if (method.name == "asBinder") binder else reply(method.name, arguments.toList())
            } as IInterface
            binder.attachInterface(owner, descriptor)
            ShadowServiceManager.addBinderService(name, type, owner)
        }
    }

}
