package com.zoffl.mybot.ui.chat

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.mockChatActions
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
class ChatAttachmentFailureTest {
    @get:Rule val directory = TemporaryFolder()
    private val image = ChatImage("/sessions/current/attachments/image.png", "image/png")
    private val store = ViewModelStore()

    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun chat(importAttachment: suspend (Uri) -> Result<ChatImage, String>): ChatViewModel =
        createChatViewModel(SavedStateHandle(), "/projects/current", TestComponents(),
            actions = mockChatActions({}, null, {}), importAttachment = importAttachment).also { store.put("chat", it) }

    @Test
    fun aFailedImportRemovesItsIntermediateAndAllowsAnotherImage() = runTest {
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val model = chat { uri ->
            when (uri) {
                Uri.fromFile(intermediate) -> Result.Failure("Image could not be decoded")
                picked -> Result.Success(image)
                else -> error("Unexpected image URI")
            }
        }
        model.onChatContentShown()
        model.onCameraResult(intermediate.path, true, null)
        assertFalse(intermediate.exists())
        assertEquals("Image could not be decoded", model.state.value.composer.attachmentMenu.error)
        assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        model.onImagePicked(picked, null)
        assertEquals(listOf(image), model.state.value.composer.draft.attachments)
        assertNull(model.state.value.composer.attachmentMenu.error)
    }

    @Test
    fun anUnexpectedImportFailureStillReleasesTheIntermediateFile() = runTest {
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val model = chat { uri ->
            when (uri) {
                Uri.fromFile(intermediate) -> throw IllegalStateException()
                picked -> throw IllegalArgumentException("Image is too large")
                else -> error("Unexpected image URI")
            }
        }
        model.onChatContentShown()
        model.onCameraResult(intermediate.path, true, null)
        assertFalse(intermediate.exists())
        assertEquals("Could not attach the image.", model.state.value.composer.attachmentMenu.error)
        assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        model.onImagePicked(picked, null)
        assertEquals("Image is too large", model.state.value.composer.attachmentMenu.error)
    }

    @Test
    fun aRetiredImportsFailureCannotReplaceTheCurrentImportsMessage() = runTest {
        val first = CompletableDeferred<Result<ChatImage, String>>()
        val second = CompletableDeferred<Result<ChatImage, String>>()
        val retiredFile = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val model = chat { uri ->
            when (uri) {
                Uri.fromFile(retiredFile) -> withContext(NonCancellable) { first.await() }
                picked -> second.await()
                else -> error("Unexpected image URI")
            }
        }
        model.onChatContentShown()
        model.onCameraResult(retiredFile.path, true, null)
        model.onImagePicked(picked, null)
        second.complete(Result.Failure("Current failure"))
        runCurrent()
        assertEquals("Current failure", model.state.value.composer.attachmentMenu.error)
        first.complete(Result.Failure("Retired failure"))
        runCurrent()
        assertEquals("Current failure", model.state.value.composer.attachmentMenu.error)
        assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        assertFalse(retiredFile.exists())
    }

    @Test
    fun discardingAConversationClearsItsAttachmentErrorDuringRecreation() = runTest {
        val model = chat { error("Unexpected image import") }
        model.onChatContentShown()
        model.onImagePickerLaunchFailed("Previous failure")
        model.onChatContentDisposed(discardDraft = true, recreatingActivity = true)
        assertNull(model.state.value.composer.attachmentMenu.error)
    }

    @Test
    fun closingTheComposerCancelsImportAndDeletesItsIntermediateFile() = runTest {
        val intermediate = directory.newFile()
        var cancelled = false
        val model = chat {
            try { awaitCancellation() } finally { cancelled = true }
        }
        model.onChatContentShown()
        model.onCameraResult(intermediate.path, true, null)
        assertTrue(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        store.clear()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(intermediate.exists())
    }
}
