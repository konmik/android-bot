package com.zoffl.mybot.ui.chat

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun aFailedImportRemovesItsIntermediateAndAllowsAnotherImage() = runTest {
        val saved = SavedStateHandle()
        val draft = ChatDraft(saved)
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(intermediate)) } returns Result.Failure("Image could not be decoded")
            coEvery { importImage(picked) } returns Result.Success(image)
        }
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, draft, Result.Success(conversation))
        session.enter()
        session.beginCamera(intermediate.path, "/projects/current")
        session.cameraResult(true)
        assertFalse(intermediate.exists())
        assertEquals("Image could not be decoded", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        session.requestImagePicker("/projects/current")
        session.pickedImage(picked)
        assertEquals(listOf(image), draft.state.value.attachments)
        assertNull(session.state.value.attachmentError)
    }

    @Test
    fun anUnexpectedImportFailureStillReleasesTheIntermediateFile() = runTest {
        val saved = SavedStateHandle()
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(intermediate)) } throws IllegalStateException()
            coEvery { importImage(picked) } throws IllegalArgumentException("Image is too large")
        }
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(conversation))
        session.enter()
        session.beginCamera(intermediate.path, "/projects/current")
        session.cameraResult(true)
        assertFalse(intermediate.exists())
        assertEquals("Could not attach the image.", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        session.requestImagePicker("/projects/current")
        session.pickedImage(picked)
        assertEquals("Image is too large", session.state.value.attachmentError)
    }

    @Test
    fun aRetiredImportsFailureCannotReplaceTheCurrentImportsMessage() = runTest {
        val first = CompletableDeferred<Result<ChatImage, String>>()
        val second = CompletableDeferred<Result<ChatImage, String>>()
        val saved = SavedStateHandle()
        val retiredFile = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(retiredFile)) } coAnswers { withContext(NonCancellable) { first.await() } }
            coEvery { importImage(picked) } coAnswers { second.await() }
        }
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(conversation))
        session.enter()
        session.beginCamera(retiredFile.path, "/projects/current")
        session.cameraResult(true)
        session.requestImagePicker("/projects/current")
        session.pickedImage(picked)
        second.complete(Result.Failure("Current failure"))
        runCurrent()
        assertEquals("Current failure", session.state.value.attachmentError)
        first.complete(Result.Failure("Retired failure"))
        runCurrent()
        assertEquals("Current failure", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        assertFalse(retiredFile.exists())
    }

    @Test
    fun discardingAConversationRemovesItsCameraCaptureAndPickerTarget() = runTest {
        val saved = SavedStateHandle()
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(mockk()))
        val capture = directory.newFile()
        session.enter()
        session.beginCamera(capture.path, "/projects/current")
        session.requestImagePicker("/projects/current")
        session.showAttachmentError("Previous failure")
        session.leave(discardSession = true, recreating = true)
        assertFalse(capture.exists())
        assertNull(session.takeCameraCapture())
        assertNull(session.takePickerCwd())
        assertNull(session.state.value.attachmentRequest)
        assertNull(session.state.value.attachmentError)
    }

    @Test
    fun closingTheComposerCancelsImportAndDeletesItsPendingCameraCapture() = runTest {
        val saved = SavedStateHandle()
        val capture = directory.newFile()
        val intermediate = directory.newFile()
        var cancelled = false
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(intermediate)) } coAnswers {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(conversation))
        session.enter()
        session.beginCamera(intermediate.path, "/projects/current")
        session.cameraResult(true)
        session.beginCamera(capture.path, "/projects/current")
        assertTrue(session.state.value.importingImage)
        session.close()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(capture.exists())
        assertFalse(intermediate.exists())
        assertNull(session.takeCameraCapture())
    }
}
