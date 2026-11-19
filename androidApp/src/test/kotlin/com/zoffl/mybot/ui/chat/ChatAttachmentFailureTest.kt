package com.zoffl.mybot.ui.chat

import android.app.Application
import android.net.Uri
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
        val attachments = mutableListOf<ChatImage>()
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(intermediate)) } returns Result.Failure("Image could not be decoded")
            coEvery { importImage(picked) } returns Result.Success(image)
        }
        val session = ChatAttachmentSession(backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.cameraResult(intermediate.path, true) { attachments += it }
        assertFalse(intermediate.exists())
        assertEquals("Image could not be decoded", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        session.pickedImage(picked) { attachments += it }
        assertEquals(listOf(image), attachments)
        assertNull(session.state.value.attachmentError)
    }

    @Test
    fun anUnexpectedImportFailureStillReleasesTheIntermediateFile() = runTest {
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(intermediate)) } throws IllegalStateException()
            coEvery { importImage(picked) } throws IllegalArgumentException("Image is too large")
        }
        val session = ChatAttachmentSession(backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.cameraResult(intermediate.path, true, mockk())
        assertFalse(intermediate.exists())
        assertEquals("Could not attach the image.", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        session.pickedImage(picked, mockk())
        assertEquals("Image is too large", session.state.value.attachmentError)
    }

    @Test
    fun aRetiredImportsFailureCannotReplaceTheCurrentImportsMessage() = runTest {
        val first = CompletableDeferred<Result<ChatImage, String>>()
        val second = CompletableDeferred<Result<ChatImage, String>>()
        val retiredFile = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(retiredFile)) } coAnswers { withContext(NonCancellable) { first.await() } }
            coEvery { importImage(picked) } coAnswers { second.await() }
        }
        val session = ChatAttachmentSession(backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.cameraResult(retiredFile.path, true, mockk())
        session.pickedImage(picked, mockk())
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
    fun discardingAConversationClearsItsAttachmentErrorDuringRecreation() = runTest {
        val session = ChatAttachmentSession(backgroundScope, Result.Success(mockk()), mockk())
        session.enter()
        session.imagePickerLaunchFailed("Previous failure")
        session.leave(discardSession = true, recreating = true)
        assertNull(session.state.value.attachmentError)
    }

    @Test
    fun closingTheComposerCancelsImportAndDeletesItsIntermediateFile() = runTest {
        val intermediate = directory.newFile()
        var cancelled = false
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(intermediate)) } coAnswers {
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        val session = ChatAttachmentSession(backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.cameraResult(intermediate.path, true, mockk())
        assertTrue(session.state.value.importingImage)
        session.close()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(intermediate.exists())
    }
}
