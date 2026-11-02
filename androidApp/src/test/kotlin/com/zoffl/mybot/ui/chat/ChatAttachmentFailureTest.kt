package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.result.Result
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

@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentFailureTest {
    @get:Rule val directory = TemporaryFolder()
    private val image = ChatImage("/sessions/current/attachments/image.png", "image/png")

    @Test
    fun aFailedImportRemovesItsIntermediateAndAllowsAnotherImage() = runTest {
        val received = mutableListOf<ChatImage>()
        val session = ChatAttachmentSession(SavedStateHandle(), "current", backgroundScope, { received.add(it) }, { _, _ -> Result.Failure("No image import in this fixture") })
        val intermediate = directory.newFile()
        session.enter()
        session.importImage("current", intermediate) { Result.Failure("Image could not be decoded") }
        assertFalse(intermediate.exists())
        assertEquals("Image could not be decoded", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        session.importImage("current") { Result.Success(image) }
        assertEquals(listOf(image), received)
        assertNull(session.state.value.attachmentError)
    }

    @Test
    fun anUnexpectedImportFailureStillReleasesTheIntermediateFile() = runTest {
        val session = ChatAttachmentSession(SavedStateHandle(), "current", backgroundScope, {}, { _, _ -> Result.Failure("No image import in this fixture") })
        val intermediate = directory.newFile()
        session.enter()
        session.importImage("current", intermediate) { throw IllegalStateException() }
        assertFalse(intermediate.exists())
        assertEquals("Could not attach the image.", session.state.value.attachmentError)
        assertFalse(session.state.value.importingImage)
        session.importImage("current") { throw IllegalArgumentException("Image is too large") }
        assertEquals("Image is too large", session.state.value.attachmentError)
    }

    @Test
    fun aRetiredImportsFailureCannotReplaceTheCurrentImportsMessage() = runTest {
        val first = CompletableDeferred<Result<ChatImage, String>>()
        val second = CompletableDeferred<Result<ChatImage, String>>()
        val session = ChatAttachmentSession(SavedStateHandle(), "current", backgroundScope, {}, { _, _ -> Result.Failure("No image import in this fixture") })
        val retiredFile = directory.newFile()
        session.enter()
        session.importImage("current", retiredFile) { withContext(NonCancellable) { first.await() } }
        session.importImage("current") { second.await() }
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
        val session = ChatAttachmentSession(saved, "current", backgroundScope, {}, { _, _ -> Result.Failure("No image import in this fixture") })
        val capture = directory.newFile()
        session.enter()
        session.beginCamera(capture.path, "current")
        session.requestImagePicker("current")
        session.showAttachmentError("Previous failure")
        session.leave(discardSession = true, recreating = true)
        assertFalse(capture.exists())
        assertNull(session.takeCameraCapture())
        assertNull(session.takePickerSession())
        assertNull(session.state.value.attachmentRequest)
        assertNull(session.state.value.attachmentError)
    }

    @Test
    fun closingTheComposerCancelsImportAndDeletesItsPendingCameraCapture() = runTest {
        val session = ChatAttachmentSession(SavedStateHandle(), "current", backgroundScope, {}, { _, _ -> Result.Failure("No image import in this fixture") })
        val capture = directory.newFile()
        val intermediate = directory.newFile()
        var cancelled = false
        session.enter()
        session.beginCamera(capture.path, "current")
        session.importImage("current", intermediate) {
            try { awaitCancellation() } finally { cancelled = true }
        }
        assertTrue(session.state.value.importingImage)
        session.close()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(capture.exists())
        assertFalse(intermediate.exists())
        assertNull(session.takeCameraCapture())
    }
}
