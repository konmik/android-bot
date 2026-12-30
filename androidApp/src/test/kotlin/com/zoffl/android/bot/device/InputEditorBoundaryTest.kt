package com.zoffl.android.bot.device

import android.app.Application
import android.content.Intent
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import com.zoffl.android.bot.AdbInputMethod
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputReply
import com.zoffl.android.bot.stateful.device.AdbInputSession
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
    fun textAndEditorActionsRequireAnEditorSession() = withEditor { runner, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot("message"))
        for (session in listOf(-1L, -2L)) {
            assertEquals("stale_input", (runner.typeText(expectedSession = session) as AdbInputReply.Failed).error)
            assertEquals("stale_input", (runner.performEditorAction(expectedSession = session) as AdbInputReply.Failed).error)
        }
        assertTrue(editor.replacements.isEmpty())
        assertTrue(editor.actions.isEmpty())
    }

    @Test
    fun anEditorThatDisappearsBeforeReadingTextIsReportedStale() = withEditor { runner, _, editor ->
        editor.snapshots.add(null)
        assertEquals("stale_input", (runner.typeText() as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun anEditorThatDisappearsAfterReplacingTextIsReportedStale() = withEditor { runner, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(null)
        assertEquals("stale_input", (runner.typeText() as AdbInputReply.Failed).error)
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun partialAndUnavailableEditorSnapshotsAreNeverReplaced() = withEditor { runner, _, editor ->
        for (before in listOf(snapshot(null), snapshot("old", 2), snapshot("old", partial = 0))) {
            editor.snapshots.add(before)
            assertEquals("action_failed", (runner.typeText() as AdbInputReply.Failed).error)
        }
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aRejectedReplacementIsReportedWithoutASecondRead() = withEditor { runner, _, editor ->
        editor.acceptReplacement = false
        editor.snapshots.add(snapshot("old"))
        assertEquals("action_failed", (runner.typeText() as AdbInputReply.Failed).error)
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun replacementRequiresTheEntireResultToMatch() = withEditor { runner, _, editor ->
        for (after in listOf(snapshot("message", 1), snapshot("message", partial = 0), snapshot("changed"), snapshot(null))) {
            editor.snapshots.add(snapshot("old"))
            editor.snapshots.add(after)
            assertEquals("action_failed", (runner.typeText() as AdbInputReply.Failed).error)
        }
    }

    @Test
    fun replacingTextChecksTheCompleteEditorResult() = withEditor { runner, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot("message"))
        assertTrue(runner.typeText() is AdbInputReply.Performed)
        assertEquals(listOf("message"), editor.replacements)
    }

    @Test
    fun missingTextValueClearsTheEditor() = withEditor { runner, _, editor ->
        editor.snapshots.add(snapshot("old"))
        editor.snapshots.add(snapshot(""))
        assertTrue(runner.typeText(value = "") is AdbInputReply.Performed)
        assertEquals(listOf(""), editor.replacements)
    }

    @Test
    fun explicitAndStandardEditorActionsReachTheInputConnection() = withEditor { runner, _, editor ->
        editor.info!!.actionId = 72
        assertTrue(runner.performEditorAction() is AdbInputReply.Performed)
        editor.info!!.actionId = 0
        editor.info!!.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_FULLSCREEN
        assertTrue(runner.performEditorAction() is AdbInputReply.Performed)
        assertEquals(listOf(72, EditorInfo.IME_ACTION_SEND), editor.actions)
        editor.acceptAction = false
        assertEquals("action_failed", (runner.performEditorAction() as AdbInputReply.Failed).error)
    }

    @Test
    fun aPreviousSessionCannotModifyTheNextEditor() = withEditor { runner, service, editor ->
        val previous = (runner.acquireSession() as AdbInputReply.Session).session
        service.onStartInput(editor.info, false)
        assertEquals("stale_input", (runner.typeText(expectedSession = previous) as AdbInputReply.Failed).error)
        val current = (runner.acquireSession() as AdbInputReply.Session).session
        assertTrue(current > previous)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aStoppedEditorCannotAcceptInput() = withEditor { runner, _, editor ->
        editor.started = false
        val failure = runner.acquireSession() as AdbInputReply.Failed
        assertEquals("input_pending", failure.error)
        assertEquals(false, failure.inputStarted)
    }

    @Test
    fun aMissingConnectionCannotAcceptInput() = withEditor { runner, _, editor ->
        editor.connected = false
        val failure = runner.acquireSession() as AdbInputReply.Failed
        assertEquals("input_pending", failure.error)
        assertEquals(false, failure.hasConnection)
    }

    @Test
    fun missingEditorInformationCannotAcceptInput() = withEditor { runner, _, editor ->
        editor.info = null
        val failure = runner.acquireSession() as AdbInputReply.Failed
        assertEquals("input_pending", failure.error)
        assertEquals(0, failure.inputType)
        assertEquals(null, failure.packageName)
    }

    @Test
    fun anEditorWithNoInputTypeCannotAcceptInput() = withEditor { runner, _, editor ->
        editor.info!!.inputType = 0
        assertEquals("not_found", (runner.acquireSession() as AdbInputReply.Failed).error)
    }

    @Test
    fun acquisitionWaitsForANewerBindingBeforeReportingANonEditableWindow() = withEditor { runner, service, editor ->
        val previous = (runner.acquireSession() as AdbInputReply.Session).session
        editor.info!!.inputType = 0
        assertEquals("stale_input", (runner.acquireSession(afterSession = previous) as AdbInputReply.Failed).error)
        service.onStartInput(editor.info, false)
        assertEquals("not_found", (runner.acquireSession(afterSession = previous) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun aFreshNonEditableWindowDoesNotRequireAnInputConnection() = withEditor { runner, _, editor ->
        editor.connected = false
        editor.info!!.inputType = 0
        assertEquals("not_found", (runner.acquireSession() as AdbInputReply.Failed).error)
    }

    @Test
    fun acquisitionRejectsBindingsForAnotherPackageOrDisplayWithoutEditing() = withEditor { runner, _, editor ->
        assertEquals("stale_input", (runner.acquireSession(pkg = "another.app") as AdbInputReply.Failed).error)
        assertEquals("stale_input", (runner.acquireSession(displayId = 123) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun commandsForAnotherApplicationCannotReachTheEditor() = withEditor { runner, _, editor ->
        assertEquals("not_found", (runner.typeText(pkg = "another.app") as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    @Test
    fun commandsForAnotherDisplayCannotReachTheEditor() = withEditor { runner, _, editor ->
        assertEquals("not_found", (runner.typeText(displayId = 123) as AdbInputReply.Failed).error)
        assertTrue(editor.replacements.isEmpty())
    }

    private fun snapshot(text: CharSequence?, start: Int = 0, partial: Int = -1) = ExtractedText().apply {
        this.text = text
        startOffset = start
        partialStartOffset = partial
    }

    private fun interface EditorBoundaryCase {
        suspend fun TestScope.run(runner: EditorRunner, service: AdbInputMethod, editor: NativeEditor)
    }

    private fun withEditor(block: EditorBoundaryCase) = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val dispatchers = mockDispatchers(dispatcher)
        val editor = NativeEditor()
        val gateway = AdbInputGateway(dispatchers)
        val session = AdbInputSession(mockAdbConnection(), gateway, mockk(), dispatchers)
        val service = AdbInputMethod(gateway)
        val controller = ServiceController.of(service, Intent()).create()
        try {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ReflectionHelpers.setField(service, "mBase", service.baseContext.createDisplayContext(display))
            service.onStartInput(editor.info, false)
            with(block) { run(EditorRunner(service, editor, session, gateway), service, editor) }
        } finally {
            controller.destroy()
            Dispatchers.resetMain()
        }
    }

    private class EditorRunner(
        private val service: AdbInputMethod,
        private val editor: NativeEditor,
        private val session: AdbInputSession,
        private val gateway: AdbInputGateway,
    ) {
        private fun syncEditor() {
            ReflectionHelpers.setField(service, "mInputStarted", editor.started)
            ReflectionHelpers.setField(service, "mStartedInputConnection", editor.connection.takeIf { editor.connected })
            ReflectionHelpers.setField(service, "mInputEditorInfo", editor.info)
        }

        suspend fun acquireSession(
            pkg: String = "editor.app",
            displayId: Int = Display.DEFAULT_DISPLAY,
            afterSession: Long = -1L,
        ): AdbInputReply {
            syncEditor()
            return gateway.acquireSession(session.state.value.generation, pkg, displayId, afterSession)
        }

        suspend fun typeText(
            pkg: String = "editor.app",
            displayId: Int = Display.DEFAULT_DISPLAY,
            expectedSession: Long = 1L,
            value: String = "message",
        ): AdbInputReply {
            syncEditor()
            return gateway.typeText(session.state.value.generation, pkg, displayId, expectedSession, value)
        }

        suspend fun performEditorAction(
            pkg: String = "editor.app",
            displayId: Int = Display.DEFAULT_DISPLAY,
            expectedSession: Long = 1L,
        ): AdbInputReply {
            syncEditor()
            return gateway.performEditorAction(session.state.value.generation, pkg, displayId, expectedSession)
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
