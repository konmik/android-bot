package com.zoffl.mybot.device

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.HiddenDisplayController
import com.zoffl.mybot.gateway.device.HiddenDisplayGeometry
import com.zoffl.mybot.gateway.device.HiddenInputAction
import com.zoffl.mybot.gateway.device.HiddenInputController
import com.zoffl.mybot.gateway.device.HiddenInputProviderGateway
import com.zoffl.mybot.gateway.device.HiddenOwnerDisplay
import com.zoffl.mybot.gateway.device.HiddenShell
import com.zoffl.mybot.gateway.device.HiddenTasks
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = InputMethodTransactionTest.NativeApplication::class)
class InputMethodTransactionTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockNativeServiceAccess() {
            mockNativeStatic("android.app.ActivityManager", "getService") { (RuntimeEnvironment.getApplication() as NativeApplication).manager }
            mockNativeStatic("android.app.ActivityTaskManager", "getService") { (RuntimeEnvironment.getApplication() as NativeApplication).tasks }
        }

        @JvmStatic
        @AfterClass
        fun releaseNativeServiceMocks() {
            unmockkStatic(Class.forName("android.app.ActivityManager").kotlin)
            unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
        }
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Before
    fun provideTheNativeShellIdentity() { ShadowProcess.setUid(2000) }

    @Test
    fun textEntryRestoresTheKeyboardAndClearsItsRecoveryRecord() = withInput { input ->
        input.perform("owner", null, false, null, typeAction()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun rejectedTextStillRestoresTheKeyboardAndReturnsTheActionFailure() = withInput { input ->
        app.editError = "action_failed"
        assertEquals("action_failed", input.perform("owner", null, false, null, typeAction()).assertFailure().code)
        assertTrue(app.entered.isEmpty())
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun aFailedKeyboardSwitchRemovesTheTemporaryKeyboardAndClearsRecovery() = withInput { input ->
        app.switchError = true
        assertEquals("keyboard_switch_failed", input.perform("owner", null, false, null, typeAction()).assertFailure().code)
        assertTrue(app.entered.isEmpty())
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun anExternalKeyboardChoiceIsNotOverwrittenWhenTextEntryFinishes() = withInput { input ->
        app.keyboardChosenDuringEdit = "user/.Keyboard"
        input.perform("owner", null, false, null, typeAction()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("user/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard", "user/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    fun anAlreadyEnabledBotKeyboardRemainsEnabledAfterTheOperation() = withInput { input ->
        app.enabled.add("com.example/com.zoffl.mybot.service.device.AdbInputMethod")
        input.perform("owner", null, false, null, typeAction()).assertSuccess()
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
        input.perform("owner", null, false, null, typeAction()).assertSuccess()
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
            input.perform("owner", null, false, null, typeAction()).assertSuccess()
            assertEquals(selected, app.current)
            assertTrue(app.enabled.contains(selected))
            assertNull(app.recovery)
        }
    }

    @Test
    fun typingOnAVirtualDisplayRestoresTheGlobalKeyboard() = withInput(virtualDisplayId = 7) { input ->
        input.perform("owner", null, true, null, typeAction()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
        assertNull(app.recovery)
    }

    @Test
    @Config(sdk = [35])
    fun virtualEditingLeavesPendingGlobalKeyboardRecoveryAvailable() = withInput(virtualDisplayId = 7) { input ->
        val selected = "com.example/com.zoffl.mybot.service.device.AdbInputMethod"
        app.current = selected
        app.enabled.add(selected)
        app.recovery = Bundle().apply {
            putString("previous", "original/.Keyboard")
            putString("enabled", "original/.Keyboard")
        }

        input.perform("owner", null, true, null, typeAction()).assertSuccess()
        input.perform("owner", null, true, null, editorAction()).assertSuccess()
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
    fun virtualEditingSucceedsWhenKeyboardRecoveryCannotBeSavedOrCleared() = withInput(virtualDisplayId = 7) { input ->
        for (failingOperation in listOf("prepare", "clear")) {
            app.failingRecoveryOperation = failingOperation
            input.perform("owner", null, true, null, typeAction()).assertSuccess()
            input.perform("owner", null, true, null, editorAction()).assertSuccess()
        }
        assertEquals(listOf("A message", "A message"), app.entered)
        assertEquals(2, app.editorActions)
        assertEquals("original/.Keyboard", app.current)
        assertEquals(setOf("original/.Keyboard"), app.enabled)
    }

    @Test
    fun failedRestorationCanBeRecoveredByTheNextInputRecovery() = withInput { input ->
        app.restoreError = true
        assertEquals("keyboard_restore_failed", input.perform("owner", null, false, null, typeAction()).assertFailure().code)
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
        assertEquals("action_failed", input.perform("owner", null, false, null, typeAction()).assertFailure().code)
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
            assertEquals(failure, input.perform("owner", null, false, null, typeAction()).assertFailure())
            assertEquals("original/.Keyboard", app.current)
            assertEquals(setOf("original/.Keyboard"), app.enabled)
            assertTrue(app.entered.isEmpty())
            assertNull(app.recovery)
            app.commandFailures.remove(command)
        }
        input.perform("owner", null, false, null, typeAction()).assertSuccess()
        assertEquals(listOf("A message"), app.entered)
        assertNull(app.recovery)
    }

    @Test
    fun anExpiredInputDeadlineRestoresTheKeyboardWithoutEditing() = withInput { input ->
        val action = HiddenInputAction.TypeText("owner", "lease", SystemClock.uptimeMillis(), "A message")
        assertEquals("cancelled", input.perform("owner", null, false, null, action).assertFailure().code)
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
        assertEquals(failure, input.perform("owner", null, false, null, typeAction()).assertFailure())
        assertEquals(keyboard, app.current)
        assertTrue(app.enabled.contains(keyboard))
        assertTrue(app.entered.isEmpty())
        assertNull(app.recovery)
        app.commandFailures.remove(command)
        input.perform("owner", null, false, null, typeAction()).assertSuccess()
        assertEquals("original/.Keyboard", app.current)
        assertEquals(listOf("A message"), app.entered)
        assertNull(app.recovery)
    }

    private fun typeAction() = HiddenInputAction.TypeText("owner", "lease", SystemClock.uptimeMillis() + 10000, "A message")
    private fun editorAction() = HiddenInputAction.EditorAction("owner", "lease", SystemClock.uptimeMillis() + 10000)

    private fun withInput(virtualDisplayId: Int? = null, block: suspend (HiddenInputController) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val displayId = virtualDisplayId ?: 0
        app.editorDisplay = displayId
        val tasks = HiddenTasks.create(dispatcher).assertSuccess()
        val displays = mockk<HiddenDisplayController> {
            coEvery { resolveDisplayForInput(any(), any(), any(), any(), any()) } returns
                Result.Success(HiddenOwnerDisplay(displayId, virtualDisplayId != null, HiddenDisplayGeometry(displayId, 0, 640, 480)))
            coEvery { guardOwner(any()) } returns Result.Success(Unit)
        }
        val shell = mockk<HiddenShell> {
            coEvery { command(*anyVararg()) } answers { app.command(firstArg()) }
        }
        val provider = HiddenInputProviderGateway(dispatcher)
        block(HiddenInputController(
            app, tasks, displays, shell, provider,
            "com.example/com.zoffl.mybot.service.device.AdbInputMethod",
            Uri.parse("content://com.example.adb-input"),
            dispatcher,
        ))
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
