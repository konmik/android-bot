package com.zoffl.mybot.ui.chat

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")
    private val store = ViewModelStore()

    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun chat(importAttachment: suspend (Uri) -> Result<ChatImage, String>): ChatViewModel {
        val cwd = "/projects/first"
        val components = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = cwd)))
        return createChatViewModel(SavedStateHandle(), cwd, components,
            actions = mockChatActions({}, null, {}, control = { true }), importAttachment = importAttachment)
            .also { store.put("chat", it) }
    }

    @Test
    fun discardingAttachmentsKeepsTheCurrentScreenLifecycle() = runTest {
        val picked = Uri.parse("content://fixture/image.png")
        var loads = 0
        val model = chat {
            assertEquals(picked, it)
            loads++
            Result.Success(image)
        }
        model.onChatContentShown()
        model.onChatContentDisposed()
        model.clearChat()
        model.onImagePicked(picked, null)
        runCurrent()
        assertEquals(0, loads)
        assertTrue(model.state.value.composer.draft.attachments.isEmpty())
        model.onChatContentShown()
        val previousClearId = model.state.value.composer.attachmentMenu.clearId
        model.clearChat()
        runCurrent()
        model.onImagePicked(picked, previousClearId)
        runCurrent()
        assertEquals(0, loads)
        model.onImagePicked(picked, model.state.value.composer.attachmentMenu.clearId)
        runCurrent()
        assertEquals(1, loads)
        assertEquals(listOf(image), model.state.value.composer.draft.attachments)
    }

    @Test
    fun anInactiveComposerDiscardsALateCameraResult() = runTest {
        val capture = temporary.newFile("retired-capture.jpg")
        var loads = 0
        val model = chat {
            loads++
            Result.Success(image)
        }
        model.onChatContentShown()
        model.onChatContentDisposed()
        model.onCameraResult(capture.path, true, null)
        runCurrent()

        assertEquals(0, loads)
        assertTrue(model.state.value.composer.draft.attachments.isEmpty())
        assertFalse(capture.exists())
        assertNull(model.state.value.composer.attachmentMenu.error)
    }

    @Test
    fun recreatingDuringImportKeepsTheCameraImportAndItsResult() = runTest {
        val capture = temporary.newFile("recreated-capture.jpg")
        val imported = CompletableDeferred<ChatImage>()
        val model = chat {
            assertEquals(Uri.fromFile(capture), it)
            Result.Success(imported.await())
        }
        model.onChatContentShown()
        model.onCameraResult(capture.path, true, null)
        model.onChatContentDisposed(recreatingActivity = true)
        runCurrent()

        assertTrue(capture.exists())
        assertTrue(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        model.onChatContentShown()
        imported.complete(image)
        runCurrent()

        assertEquals(listOf(image), model.state.value.composer.draft.attachments)
        assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        assertFalse(capture.exists())
    }

    @Test
    fun leavingDuringImportRemovesTheCameraIntermediateAndReleasesTheComposer() = runTest {
        val capture = temporary.newFile("capture.jpg")
        val model = chat { awaitCancellation() }
        model.onChatContentShown()
        model.onCameraResult(capture.path, true, null)
        model.onChatContentDisposed()
        runCurrent()

        assertFalse(capture.exists())
        assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        assertTrue(model.state.value.composer.draft.attachments.isEmpty())
    }

    @Test
    fun anOldImportCannotChangeTheReopenedComposersBusyStateOrImages() = runTest {
        val old = CompletableDeferred<ChatImage>()
        val current = CompletableDeferred<ChatImage>()
        val previousUri = Uri.parse("content://fixture/old.png")
        val currentUri = Uri.parse("content://fixture/current.png")
        val model = chat { uri ->
            when (uri) {
                previousUri -> withContext(NonCancellable) { Result.Success(old.await()) }
                currentUri -> Result.Success(current.await())
                else -> error("Unexpected image URI")
            }
        }
        model.onChatContentShown()
        model.onImagePicked(previousUri, null)
        runCurrent()
        model.onChatContentDisposed()
        model.onChatContentShown()
        model.onImagePicked(currentUri, null)
        runCurrent()
        old.complete(ChatImage("/sessions/first/attachments/stale.png", "image/png"))
        runCurrent()

        assertTrue(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        assertTrue(model.state.value.composer.draft.attachments.isEmpty())

        current.complete(image)
        runCurrent()
        assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        assertEquals(listOf(image), model.state.value.composer.draft.attachments)
    }
}
