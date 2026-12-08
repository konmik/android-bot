package com.zoffl.mybot.device

import org.junit.After
import io.mockk.unmockkStatic
import io.mockk.every
import io.mockk.mockk
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.pm.ProviderInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenInputController
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.stateful.device.HiddenTarget

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = InputMethodTransactionTest.NativeApplication::class)
class InputMethodTransactionTest {
    @Before
    fun mockNativeServiceAccess() {
        mockNativeStatic("android.app.ActivityManager", "getService") { (RuntimeEnvironment.getApplication() as NativeApplication).manager }
        mockNativeStatic("android.app.ActivityTaskManager", "getService") { (RuntimeEnvironment.getApplication() as NativeApplication).tasks }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(Class.forName("android.app.ActivityManager").kotlin)
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Before
    fun provideTheNativeShellIdentity() { ShadowProcess.setUid(2000) }

    @Test
    fun textEntryRestoresTheKeyboardAndClearsItsRecoveryRecord() = withInput { input ->
        input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun rejectedTextStillRestoresTheKeyboardAndReturnsTheActionFailure() = withInput { input ->
        app.editError = "action_failed"
        assertEquals("action_failed", input.perform(null, 0, "type", arguments(), JSONObject()).assertFailure().code)
        assertTrue(app.entered.isEmpty())
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun aFailedKeyboardSwitchRemovesTheTemporaryKeyboardAndClearsRecovery() = withInput { input ->
        app.switchError = true
        assertEquals("keyboard_switch_failed", input.perform(null, 0, "type", arguments(), JSONObject()).assertFailure().code)
        assertTrue(app.entered.isEmpty())
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun anExternalKeyboardChoiceIsNotOverwrittenWhenTextEntryFinishes() = withInput { input ->
        app.keyboardChosenDuringEdit = "user/.Keyboard"
        input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("user/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard", "user/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun anAlreadyEnabledBotKeyboardRemainsEnabledAfterTheOperation() = withInput { input ->
        app.enabled.add("com.example/com.zoffl.mybot.service.device.AdbInputMethod")
        input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard", "com.example/com.zoffl.mybot.service.device.AdbInputMethod"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun persistedRecoveryRestoresThePreviousKeyboardWithoutEditingText() = withInput { input ->
        app.current = "com.example/com.zoffl.mybot.service.device.AdbInputMethod"
        app.enabled.add(app.current)
        app.recovery = Bundle().apply {
            putString("previous", "original/.Keyboard")
            putString("enabled", "original/.Keyboard")
        }
        input.recoverInput().assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertTrue(app.entered.isEmpty())
        assertNull(app.recovery)
    }

    @Test
    @Config(sdk = [35])
    fun aPreviouslySelectedBotKeyboardRestoresTheDeviceKeyboard() = withInput { input ->
        app.current = "com.example/com.zoffl.mybot.service.device.AdbInputMethod"
        app.enabled.add(app.current)
        app.deviceKeyboard = "original/.Keyboard"
        input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("original/.Keyboard", app.current)
        assertTrue(app.enabled.contains("com.example/com.zoffl.mybot.service.device.AdbInputMethod"))
        assertNull(app.recovery)
    }

    @Test
    @Config(sdk = [35])
    fun aMissingDeviceKeyboardDoesNotSelectAnInvalidKeyboard() = withInput { input ->
        val selected = "com.example/com.zoffl.mybot.service.device.AdbInputMethod"
        app.current = selected
        app.enabled.add(selected)
        for (missing in listOf("", "null")) {
            app.deviceKeyboard = missing
            input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
            assertEquals(selected, app.current)
            assertTrue(app.enabled.contains(selected))
            assertNull(app.recovery)
        }
    }

    @Test
    fun typingOnAVirtualDisplayRestoresTheGlobalKeyboard() = withTarget { input, target ->
        input.perform(target, target.state.value.displayId, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    @Config(sdk = [35])
    fun virtualEditingLeavesPendingGlobalKeyboardRecoveryAvailable() = withTarget { input, target ->
        val selected = "com.example/com.zoffl.mybot.service.device.AdbInputMethod"
        app.current = selected
        app.enabled.add(selected)
        app.recovery = Bundle().apply {
            putString("previous", "original/.Keyboard")
            putString("enabled", "original/.Keyboard")
        }

        val displayId = target.state.value.displayId
        input.perform(target, displayId, "type", arguments(), JSONObject()).assertSuccess()
        input.perform(target, displayId, "editor-action", arguments().apply { remove("value") }, JSONObject()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals(1, app.editorActions)
        assertEquals(selected, app.current)

        input.recoverInput().assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    @Config(sdk = [35])
    fun virtualEditingSucceedsWhenKeyboardRecoveryCannotBeSavedOrCleared() = withTarget { input, target ->
        val displayId = target.state.value.displayId
        for (failingOperation in listOf("prepare", "clear")) {
            app.failingRecoveryOperation = failingOperation
            input.perform(target, displayId, "type", arguments(), JSONObject()).assertSuccess()
            input.perform(target, displayId, "editor-action", arguments().apply { remove("value") }, JSONObject()).assertSuccess()
        }
        assertEquals(listOf("A message", "A message"), app.entered)
        assertEquals(2, app.editorActions)
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
    }

    @Test
    fun failedRestorationCanBeRecoveredByTheNextInputRecovery() = withInput { input ->
        app.restoreError = true
        assertEquals("keyboard_restore_failed", input.perform(null, 0, "type", arguments(), JSONObject()).assertFailure().code)
        app.restoreError = false
        input.recoverInput().assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun anActionFailureStillAllowsLaterRecoveryAfterRestorationAlsoFails() = withInput { input ->
        app.editError = "action_failed"
        app.restoreError = true
        assertEquals("action_failed", input.perform(null, 0, "type", arguments(), JSONObject()).assertFailure().code)
        app.restoreError = false
        input.recoverInput().assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertTrue(app.entered.isEmpty())
        assertNull(app.recovery)
    }

    @Test
    fun aSettingsReadFailureLeavesTheKeyboardUnchangedAndAllowsRetry() = withInput { input ->
        for (setting in listOf("default_input_method", "enabled_input_methods")) {
            val command = listOf("settings", "get", "secure", setting)
            val failure = DeviceError("adb_failed", "Settings access denied")
            app.commandFailures[command] = failure
            assertEquals(failure, input.perform(null, 0, "type", arguments(), JSONObject()).assertFailure())
            assertEquals("original/.Keyboard", app.current)
            assertEquals(setOf("original/.Keyboard"), app.enabled)
            assertTrue(app.entered.isEmpty())
            assertNull(app.recovery)
            app.commandFailures.remove(command)
        }
        input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertNull(app.recovery)
    }

    @Test
    fun anExpiredInputDeadlineRestoresTheKeyboardWithoutEditing() = withInput { input ->
        val request = arguments().put("inputDeadline", SystemClock.uptimeMillis())
        assertEquals("cancelled", input.perform(null, 0, "type", request, JSONObject()).assertFailure().code)
        assertTrue(app.entered.isEmpty())
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    @Config(sdk = [35])
    fun anUnreadableDeviceKeyboardPreventsSwitchingAndCanBeRetried() = withInput { input ->
        val keyboard = "com.example/com.zoffl.mybot.service.device.AdbInputMethod"
        app.current = keyboard
        app.enabled.add(keyboard)
        app.deviceKeyboard = "original/.Keyboard"
        val command = listOf("settings", "get", "secure", "default_device_input_method")
        val failure = DeviceError("adb_failed", "Device keyboard access denied")
        app.commandFailures[command] = failure
        assertEquals(failure, input.perform(null, 0, "type", arguments(), JSONObject()).assertFailure())
        assertEquals(keyboard, app.current)
        assertTrue(app.enabled.contains(keyboard))
        assertTrue(app.entered.isEmpty())
        assertNull(app.recovery)
        app.commandFailures.remove(command)
        input.perform(null, 0, "type", arguments(), JSONObject()).assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(listOf("A message"), app.entered)
        assertNull(app.recovery)
    }

    private fun withTarget(block: (HiddenInputController, HiddenTarget) -> Unit) = withInput { input ->
        val reader = ImageReader.newInstance(640, 480, PixelFormat.RGBA_8888, 2)
        val display = app.getSystemService(DisplayManager::class.java).createVirtualDisplay(
            "Input transaction", 640, 480, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC)
        HiddenTarget(display, reader).use { target ->
            target.recordTask(7, selected = true)
            app.editorDisplay = target.state.value.displayId
            block(input, target)
        }
    }

    private fun arguments() = JSONObject().put("inputOwner", "owner").put("inputLease", "lease")
        .put("inputDeadline", SystemClock.uptimeMillis() + 10000).put("value", "A message")

    private fun withInput(block: (HiddenInputController) -> Unit) {
        val tasks = HiddenTasks.create().assertSuccess()
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            HiddenDisplayController(app, tasks, Handler(Looper.getMainLooper()), executor, "com.example/.AdbInputMethod", mockk<(JSONObject) -> Unit> { every { this@mockk.invoke(any<JSONObject>()) } returns Unit }).use { displays ->
                block(HiddenInputController(app, tasks, displays, "com.example", mockk<(Array<out String>) -> Result<String, DeviceError>> { every { this@mockk.invoke(any<Array<out String>>()) } answers { app.command(firstArg()) } }))
            }
        } finally { executor.shutdownNow() }
    }

    class NativeApplication : Application() {
        var current = "original/.Keyboard"
        val enabled = linkedSetOf(current)
        var generation = 1L
        var deviceKeyboard = ""
        var editorDisplay = 0
        var recovery: Bundle? = null
        var failingRecoveryOperation: String? = null
        var editError: String? = null
        var keyboardChosenDuringEdit: String? = null
        var switchError = false
        var restoreError = false
        val entered = mutableListOf<String>()
        var editorActions = 0
        val commandFailures = mutableMapOf<List<String>, DeviceError>()
        val tasks: Any by lazy {
            val type = Class.forName("android.app.IActivityTaskManager")
            mockNativeService(type, setOf("getTasks")) { _, _ ->
                listOf(task(7, editorDisplay), task(3, 0))
            }
        }
        val manager: Any by lazy {
            val type = Class.forName("android.app.IActivityManager")
            mockNativeService(type, setOf("getContentProviderExternal", "removeContentProviderExternalAsUser")) { method, _ ->
                when (method.name) {
                    "getContentProviderExternal" -> holder()
                    "removeContentProviderExternalAsUser" -> null
                    else -> throw AssertionError("Unexpected manager operation ${method.name}")
                }
            }
        }

        private fun task(id: Int, display: Int) = ActivityManager.RunningTaskInfo().apply {
            taskId = id
            topActivity = ComponentName("com.example.target", "Editor")
            javaClass.getField("displayId").setInt(this, display)
        }

        fun command(arguments: Array<out String>): Result<String, DeviceError> {
            commandFailures[arguments.toList()]?.let { return Result.Failure(it) }
            return when (arguments[0]) {
                "settings" -> Result.Success(when (arguments.last()) {
                    "default_input_method" -> current
                    "enabled_input_methods" -> enabled.joinToString(":")
                    "default_device_input_method" -> deviceKeyboard
                    else -> throw AssertionError("Unexpected setting ${arguments.last()}")
                })
                "ime" -> {
                    val keyboard = arguments[2]
                    when (arguments[1]) {
                        "enable" -> enabled.add(keyboard)
                        "disable" -> enabled.remove(keyboard)
                        "set" -> {
                            if (switchError && keyboard != "original/.Keyboard") return Result.Failure(DeviceError("keyboard_switch_failed", "Keyboard switch failed"))
                            if (restoreError && keyboard == "original/.Keyboard") return Result.Failure(DeviceError("keyboard_restore_failed", "Keyboard restore failed"))
                            current = keyboard
                            generation++
                        }
                        else -> throw AssertionError("Unexpected keyboard operation ${arguments[1]}")
                    }
                    Result.Success("")
                }
                else -> throw AssertionError("Unexpected native command ${arguments[0]}")
            }
        }

        private fun holder(): Any {
            val type = Class.forName("android.content.IContentProvider")
            val provider = mockNativeService(type, setOf("call")) { method, arguments ->
                check(method.name == "call")
                val extras = arguments[4] as Bundle
                if (arguments[2] == failingRecoveryOperation) {
                    return@mockNativeService Bundle().apply { putString("error", "recovery_failed") }
                }
                when (arguments[2]) {
                    "prepare" -> { recovery = Bundle(extras); Bundle() }
                    "clear" -> { recovery = null; Bundle() }
                    "recovery" -> recovery
                    "generation" -> Bundle().apply { putLong("generation", generation) }
                    "input" -> if (extras.getString("operation") == "session") Bundle().apply { putLong("session", generation) }
                        else if (editError != null) Bundle().apply { putString("error", editError) }
                        else {
                            assertEquals("com.example.target", extras.getString("package"))
                            assertEquals(editorDisplay, extras.getInt("displayId"))
                            assertEquals("owner", extras.getString("inputOwner"))
                            assertEquals("lease", extras.getString("inputLease"))
                            assertEquals(generation, extras.getLong("session"))
                            when (extras.getString("operation")) {
                                "type" -> entered.add(extras.getString("value")!!)
                                "editor-action" -> editorActions++
                                else -> throw AssertionError("Unexpected input operation ${extras.getString("operation")}")
                            }
                            keyboardChosenDuringEdit?.let { enabled.add(it); current = it }
                            Bundle()
                        }
                    else -> throw AssertionError("Unexpected provider operation ${arguments[2]}")
                }
            }
            return Class.forName("android.app.ContentProviderHolder").getConstructor(ProviderInfo::class.java).newInstance(ProviderInfo()).also {
                it.javaClass.getField("provider").set(it, provider)
            }
        }
    }




}
