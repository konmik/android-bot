package com.zoffl.mybot.device

import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.stateful.device.AdbInputCommand
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = Application::class)
class InputEditorBoundaryTest {
    @Test
    fun textAndEditorActionsRequireAnEditorSession() = withEditor { run, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot("message"))
        for (session in listOf(-1L, -2L)) {
            assertEquals("stale_input", (run(AdbInputCommand.Type("editor.app", Display.DEFAULT_DISPLAY, session, "message")) as AdbInputReply.Failed).error)
            assertEquals("stale_input", (run(AdbInputCommand.EditorAction("editor.app", Display.DEFAULT_DISPLAY, session)) as AdbInputReply.Failed).error)
        }
        assertTrue(editor.replacements.isEmpty())
        assertTrue(editor.actions.isEmpty())
    }

    @Test
    fun anEditorThatDisappearsBeforeReadingTextIsReportedStale() = withEditor { run, _, editor ->
        editor.snapshots.add(null)
        assertEquals("stale_input", (run(typeCommand()) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun anEditorThatDisappearsAfterReplacingTextIsReportedStale() = withEditor { run, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(null)
        assertEquals("stale_input", (run(typeCommand()) as AdbInputReply.Failed).error)
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun partialAndUnavailableEditorSnapshotsAreNeverReplaced() = withEditor { run, _, editor ->
        for (before in listOf(snapshot(null), snapshot("old", 2), snapshot("old", partial = 0))) {
            editor.snapshots.add(before)
            assertEquals("action_failed", (run(typeCommand()) as AdbInputReply.Failed).error)
        }
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aRejectedReplacementIsReportedWithoutASecondRead() = withEditor { run, _, editor ->
        editor.acceptReplacement = false
        editor.snapshots.add(snapshot("old"))
        assertEquals("action_failed", (run(typeCommand()) as AdbInputReply.Failed).error)
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun replacementRequiresTheEntireResultToMatch() = withEditor { run, _, editor ->
        for (after in listOf(snapshot("message", 1), snapshot("message", partial = 0), snapshot("changed"), snapshot(null))) {
            editor.snapshots.add(snapshot("old"))
            editor.snapshots.add(after)
            assertEquals("action_failed", (run(typeCommand()) as AdbInputReply.Failed).error)
        }
    }

    @Test
    fun replacingTextChecksTheCompleteEditorResult() = withEditor { run, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot("message"))
        assertTrue(run(typeCommand()) is AdbInputReply.Performed)
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun missingTextValueClearsTheEditor() = withEditor { run, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot(""))
        assertTrue(run(typeCommand(value = "")) is AdbInputReply.Performed)
        assertEquals(listOf(""), editor.replacements)
    }

    @Test
    fun explicitAndStandardEditorActionsReachTheInputConnection() = withEditor { run, _, editor ->
        editor.info!!.actionId = 72
        assertTrue(run(editorActionCommand()) is AdbInputReply.Performed)
        editor.info!!.actionId = 0
        editor.info!!.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_FULLSCREEN
        assertTrue(run(editorActionCommand()) is AdbInputReply.Performed)
        assertEquals(listOf(72, EditorInfo.IME_ACTION_SEND), editor.actions)
        editor.acceptAction = false
        assertEquals("action_failed", (run(editorActionCommand()) as AdbInputReply.Failed).error)
    }

    @Test
    fun aPreviousSessionCannotModifyTheNextEditor() = withEditor { run, service, editor ->
        val previous = (run(sessionCommand()) as AdbInputReply.Session).session
        service.onStartInput(editor.info, false)
        assertEquals("stale_input", (run(typeCommand(session = previous)) as AdbInputReply.Failed).error)
        val current = (run(sessionCommand()) as AdbInputReply.Session).session
        assertTrue(current > previous)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aStoppedEditorCannotAcceptInput() = withEditor { run, _, editor ->
        editor.started = false
        val failure = run(sessionCommand()) as AdbInputReply.Failed
        assertEquals("input_pending", failure.error)
        assertEquals(false, failure.inputStarted)
    }

    @Test
    fun aMissingConnectionCannotAcceptInput() = withEditor { run, _, editor ->
        editor.connected = false
        val failure = run(sessionCommand()) as AdbInputReply.Failed
        assertEquals("input_pending", failure.error)
        assertEquals(false, failure.hasConnection)
    }

    @Test
    fun missingEditorInformationCannotAcceptInput() = withEditor { run, _, editor ->
        editor.info = null
        val failure = run(sessionCommand()) as AdbInputReply.Failed
        assertEquals("input_pending", failure.error)
        assertEquals(0, failure.inputType)
        assertEquals(null, failure.packageName)
    }

    @Test
    fun anEditorWithNoInputTypeCannotAcceptInput() = withEditor { run, _, editor ->
        editor.info!!.inputType = 0
        assertEquals("not_found", (run(sessionCommand()) as AdbInputReply.Failed).error)
    }

    @Test
    fun acquisitionWaitsForANewerBindingBeforeReportingANonEditableWindow() = withEditor { run, service, editor ->
        val previous = (run(sessionCommand()) as AdbInputReply.Session).session
        editor.info!!.inputType = 0
        val query = sessionCommand(afterSession = previous)
        assertEquals("stale_input", (run(query) as AdbInputReply.Failed).error)
        service.onStartInput(editor.info, false)
        assertEquals("not_found", (run(query) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aFreshNonEditableWindowDoesNotRequireAnInputConnection() = withEditor { run, _, editor ->
        editor.connected = false
        editor.info!!.inputType = 0
        assertEquals("not_found", (run(sessionCommand()) as AdbInputReply.Failed).error)
    }

    @Test
    fun acquisitionRejectsBindingsForAnotherPackageOrDisplayWithoutEditing() = withEditor { run, _, editor ->
        assertEquals("stale_input", (run(sessionCommand(pkg = "another.app")) as AdbInputReply.Failed).error)
        assertEquals("stale_input", (run(sessionCommand(displayId = 123)) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun commandsForAnotherApplicationCannotReachTheEditor() = withEditor { run, _, editor ->
        assertEquals("not_found", (run(typeCommand(pkg = "another.app")) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun commandsForAnotherDisplayCannotReachTheEditor() = withEditor { run, _, editor ->
        assertEquals("not_found", (run(typeCommand(displayId = 123)) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    private fun sessionCommand(pkg: String = "editor.app", displayId: Int = Display.DEFAULT_DISPLAY, afterSession: Long = -1L) =
        AdbInputCommand.Session(pkg, displayId, afterSession)

    private fun typeCommand(pkg: String = "editor.app", displayId: Int = Display.DEFAULT_DISPLAY, session: Long = 1L, value: String = "message") =
        AdbInputCommand.Type(pkg, displayId, session, value)

    private fun editorActionCommand(pkg: String = "editor.app", displayId: Int = Display.DEFAULT_DISPLAY, session: Long = 1L) =
        AdbInputCommand.EditorAction(pkg, displayId, session)

    private fun snapshot(text: CharSequence?, start: Int = 0, partial: Int = -1) = ExtractedText().apply {
        this.text = text
        startOffset = start
        partialStartOffset = partial
    }

    private fun withEditor(block: suspend TestScope.(suspend (AdbInputCommand) -> AdbInputReply, AdbInputMethod, NativeEditor) -> Unit) = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val editor = NativeEditor()
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val session = AdbInputSession(leases, mockDispatchers(dispatcher))
        val lease = leases.begin("owner")
        val service = AdbInputMethod(session, AppDispatchers())
        val controller = ServiceController.of(service, Intent()).create()
        try {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ReflectionHelpers.setField(service, "mBase", service.baseContext.createDisplayContext(display))
            service.onStartInput(editor.info, false)
            block({ command ->
                ReflectionHelpers.setField(service, "mInputStarted", editor.started)
                ReflectionHelpers.setField(service, "mStartedInputConnection", editor.connection.takeIf { editor.connected })
                ReflectionHelpers.setField(service, "mInputEditorInfo", editor.info)
                session.execute("owner", lease.token, command)
            }, service, editor)
        } finally {
            controller.destroy()
            Dispatchers.resetMain()
        }
    }

    class NativeEditor {
        var started = true
        var connected = true
        var info: EditorInfo? = EditorInfo().apply { packageName = "editor.app"; inputType = 1 }
        var acceptReplacement = true
        var acceptAction = true
        val snapshots = mutableListOf<ExtractedText?>()
        val replacements = mutableListOf<String>()
        val actions = mutableListOf<Int>()
        val connection = mockk<InputConnection> {
            every { finishComposingText() } returns true
            every { getExtractedText(any(), any()) } answers { snapshots.removeAt(0) }
            every { replaceText(any(), any(), any(), any(), any()) } answers {
                replacements.add(thirdArg<CharSequence>().toString())
                acceptReplacement
            }
            every { performEditorAction(any()) } answers { actions.add(firstArg()); acceptAction }
        }
    }
}
