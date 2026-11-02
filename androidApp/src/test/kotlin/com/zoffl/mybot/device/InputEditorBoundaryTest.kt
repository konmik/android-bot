package com.zoffl.mybot.device

import android.content.Intent
import android.app.Application
import android.hardware.display.DisplayManager
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.view.Display
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowService
import org.robolectric.shadow.api.Shadow
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = Application::class,
    shadows = [InputEditorBoundaryTest.NativeEditor::class])
class InputEditorBoundaryTest {
    @Test
    fun anEditorThatDisappearsBeforeReadingTextIsReportedStale() = withEditor { service, editor ->
        editor.snapshots.add(null)
        assertEquals("stale_input", service.applyInput(arguments("type")).assertFailure().getString("error"))
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun anEditorThatDisappearsAfterReplacingTextIsReportedStale() = withEditor { service, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(null)
        assertEquals("stale_input", service.applyInput(arguments("type")).assertFailure().getString("error"))
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun partialAndUnavailableEditorSnapshotsAreNeverReplaced() = withEditor { service, editor ->
        for (before in listOf(snapshot(null), snapshot("old", 2), snapshot("old", partial = 0))) {
            editor.snapshots.add(before)
            assertEquals("action_failed", service.applyInput(arguments("type")).assertFailure().getString("error"))
        }
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aRejectedReplacementIsReportedWithoutASecondRead() = withEditor { service, editor ->
        editor.acceptReplacement = false
        editor.snapshots.add(snapshot("old"))
        assertEquals("action_failed", service.applyInput(arguments("type")).assertFailure().getString("error"))
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun replacementRequiresTheEntireResultToMatch() = withEditor { service, editor ->
        for (after in listOf(snapshot("message", 1), snapshot("message", partial = 0), snapshot("changed"), snapshot(null))) {
            editor.snapshots.add(snapshot("old"))
            editor.snapshots.add(after)
            assertEquals("action_failed", service.applyInput(arguments("type")).assertFailure().getString("error"))
        }
    }

    @Test
    fun replacingTextChecksTheCompleteEditorResult() = withEditor { service, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot("message"))
        service.applyInput(arguments("type")).assertSuccess()
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun missingTextValueClearsTheEditor() = withEditor { service, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot(""))
        service.applyInput(arguments("type").apply { remove("value") }).assertSuccess()
        assertEquals(listOf(""), editor.replacements)
    }

    @Test
    fun explicitAndStandardEditorActionsReachTheInputConnection() = withEditor { service, editor ->
        editor.info!!.actionId = 72
        service.applyInput(arguments("editor-action")).assertSuccess()
        editor.info!!.actionId = 0
        editor.info!!.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_FULLSCREEN
        service.applyInput(arguments("editor-action")).assertSuccess()
        assertEquals(listOf(72, EditorInfo.IME_ACTION_SEND), editor.actions)
        editor.acceptAction = false
        assertEquals("action_failed", service.applyInput(arguments("editor-action")).assertFailure().getString("error"))
    }

    @Test
    fun unknownOperationsDoNotModifyTheEditor() = withEditor { service, editor ->
        for (operation in listOf<String?>("unsupported", null)) {
            assertEquals("action_failed", service.applyInput(arguments(operation)).assertFailure().getString("error"))
        }
        assertTrue(editor.actions.isEmpty())
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aPreviousSessionCannotModifyTheNextEditor() = withEditor { service, editor ->
        val previous = service.applyInput(arguments("session")).assertSuccess().getLong("session")
        service.onStartInput(editor.info, false)
        assertEquals("stale_input", service.applyInput(arguments("type").apply { putLong("session", previous) })
            .assertFailure().getString("error"))
        val current = service.applyInput(arguments("session")).assertSuccess().getLong("session")
        assertTrue(current > previous)
        service.applyInput(arguments("session").apply { putLong("session", current) }).assertSuccess()
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aStoppedEditorCannotAcceptInput() = withEditor { service, editor ->
        editor.started = false
        val failure = service.applyInput(arguments("session")).assertFailure()
        assertEquals("not_found", failure.getString("error"))
        assertEquals(false, failure.getBoolean("inputStarted"))
    }

    @Test
    fun aMissingConnectionCannotAcceptInput() = withEditor { service, editor ->
        editor.connected = false
        val failure = service.applyInput(arguments("session")).assertFailure()
        assertEquals("not_found", failure.getString("error"))
        assertEquals(false, failure.getBoolean("hasConnection"))
    }

    @Test
    fun missingEditorInformationCannotAcceptInput() = withEditor { service, editor ->
        editor.info = null
        val failure = service.applyInput(arguments("session")).assertFailure()
        assertEquals("not_found", failure.getString("error"))
        assertEquals(0, failure.getInt("inputType"))
        assertEquals(null, failure.getString("package"))
    }

    @Test
    fun anEditorWithNoInputTypeCannotAcceptInput() = withEditor { service, editor ->
        editor.info!!.inputType = 0
        assertEquals("not_found", service.applyInput(arguments("session")).assertFailure().getString("error"))
    }

    @Test
    fun commandsForAnotherApplicationCannotReachTheEditor() = withEditor { service, editor ->
        assertEquals("not_found", service.applyInput(arguments("type").apply { putString("package", "another.app") })
            .assertFailure().getString("error"))
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun commandsForAnotherDisplayCannotReachTheEditor() = withEditor { service, editor ->
        assertEquals("not_found", service.applyInput(arguments("type").apply { putInt("displayId", 123) })
            .assertFailure().getString("error"))
        assertTrue(editor.replacements.isEmpty())
    }

    private fun arguments(operation: String?) = Bundle().apply {
        putString("operation", operation)
        putString("package", "editor.app")
        putInt("displayId", Display.DEFAULT_DISPLAY)
        putString("value", "message")
    }

    private fun snapshot(text: CharSequence?, start: Int = 0, partial: Int = -1) = ExtractedText().apply {
        this.text = text
        startOffset = start
        partialStartOffset = partial
    }

    private fun withEditor(block: (AdbInputMethod, NativeEditor) -> Unit) {
        val service = AdbInputMethod(AdbInputSession(AdbInputLeases()))
        val controller = ServiceController.of(service, Intent()).create()
        try {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ReflectionHelpers.setField(service, "mBase", service.baseContext.createDisplayContext(display))
            val editor = Shadow.extract<NativeEditor>(service)
            service.onStartInput(editor.info, false)
            block(service, editor)
        } finally { controller.destroy() }
    }

    @Implements(InputMethodService::class)
    class NativeEditor : ShadowService() {
        var started = true
        var connected = true
        var info: EditorInfo? = EditorInfo().apply { packageName = "editor.app"; inputType = 1 }
        var acceptReplacement = true
        var acceptAction = true
        val snapshots = mutableListOf<ExtractedText?>()
        val replacements = mutableListOf<String>()
        val actions = mutableListOf<Int>()
        private val connection = Proxy.newProxyInstance(InputConnection::class.java.classLoader,
            arrayOf(InputConnection::class.java)) { _, method, args ->
            when (method.name) {
                "getExtractedText" -> snapshots.removeAt(0)
                "replaceText" -> { replacements.add(args!![2].toString()); acceptReplacement }
                "performEditorAction" -> { actions.add(args!![0] as Int); acceptAction }
                else -> throw AssertionError("Unexpected editor operation ${method.name}")
            }
        } as InputConnection

        @Implementation
        fun getCurrentInputStarted() = started
        @Implementation
        fun getCurrentInputConnection(): InputConnection? = connection.takeIf { connected }
        @Implementation
        fun getCurrentInputEditorInfo(): EditorInfo? = info
    }
}

