package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.util.Result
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

@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")

    @Test
    fun discardingAttachmentsKeepsTheCurrentScreenLifecycleAndDropsPendingCaptures() = runTest {
        val received = mutableListOf<ChatImage>()
        val session = ChatAttachmentSession(SavedStateHandle(), "first", backgroundScope, received::add,
            mockk())
        session.enter()
        session.leave()
        session.discard()
        var loads = 0
        session.importImage("first") { loads++; Result.Success(image) }
        runCurrent()
        assertEquals(0, loads)
        assertTrue(received.isEmpty())
        session.enter()
        val capture = temporary.newFile("discarded-capture.jpg")
        session.beginCamera(capture.absolutePath, "first")
        session.beginPicker("first")
        session.discard()
        assertFalse(capture.exists())
        assertNull(session.takePickerSession())
        assertNull(session.takeCameraCapture())
        session.importImage("first") { loads++; Result.Success(image) }
        runCurrent()
        assertEquals(1, loads)
        assertEquals(listOf(image), received)
    }

    @Test
    fun anInactiveOrDifferentConversationCannotReceiveAnImage() = runTest {
        val firstImages = mutableListOf<ChatImage>()
        val secondImages = mutableListOf<ChatImage>()
        val first = ChatAttachmentSession(SavedStateHandle(), "first", backgroundScope, firstImages::add, { _, _ -> Result.Failure("No image import in this fixture") })
        val second = ChatAttachmentSession(SavedStateHandle(), "second", backgroundScope, secondImages::add, { _, _ -> Result.Failure("No image import in this fixture") })
        second.enter()
        var loads = 0
        first.importImage("first") { loads++; Result.Success(image) }
        second.importImage("first") { loads++; Result.Success(image) }
        runCurrent()

        assertEquals(0, loads)
        assertTrue(firstImages.isEmpty())
        assertTrue(secondImages.isEmpty())
        assertNull(first.state.value.attachmentError)
        assertNull(second.state.value.attachmentError)
    }

    @Test
    fun recreatingDuringImportKeepsTheCameraImportAndItsResult() = runTest {
        val capture = temporary.newFile("recreated-capture.jpg")
        val imported = CompletableDeferred<ChatImage>()
        val received = mutableListOf<ChatImage>()
        val session = ChatAttachmentSession(SavedStateHandle(), "first", backgroundScope, received::add, { _, _ -> Result.Failure("No image import in this fixture") })
        session.enter()
        session.importImage("first", capture) { Result.Success(imported.await()) }
        session.leave(recreating = true)
        runCurrent()

        assertTrue(capture.exists())
        assertTrue(session.state.value.importingImage)
        session.enter()
        imported.complete(image)
        runCurrent()

        assertEquals(listOf(image), received)
        assertFalse(session.state.value.importingImage)
        assertFalse(capture.exists())
    }

    @Test
    fun leavingDuringImportRemovesTheCameraIntermediateAndReleasesTheComposer() = runTest {
        val capture = temporary.newFile("capture.jpg")
        val received = mutableListOf<ChatImage>()
        val session = ChatAttachmentSession(SavedStateHandle(), "first", backgroundScope, received::add, { _, _ -> Result.Failure("No image import in this fixture") })
        session.enter()
        session.importImage("first", capture) { awaitCancellation() }
        session.leave()
        runCurrent()

        assertFalse(capture.exists())
        assertFalse(session.state.value.importingImage)
        assertTrue(received.isEmpty())
    }

    @Test
    fun anOldImportCannotChangeTheReopenedComposersBusyStateOrImages() = runTest {
        val old = CompletableDeferred<ChatImage>()
        val current = CompletableDeferred<ChatImage>()
        val received = mutableListOf<ChatImage>()
        val session = ChatAttachmentSession(SavedStateHandle(), "first", backgroundScope, received::add, { _, _ -> Result.Failure("No image import in this fixture") })
        session.enter()
        session.importImage("first") { withContext(NonCancellable) { Result.Success(old.await()) } }
        runCurrent()
        session.leave()
        session.enter()
        session.importImage("first") { Result.Success(current.await()) }
        runCurrent()
        old.complete(ChatImage("/sessions/first/attachments/stale.png", "image/png"))
        runCurrent()

        assertTrue(session.state.value.importingImage)
        assertTrue(received.isEmpty())

        current.complete(image)
        runCurrent()
        assertFalse(session.state.value.importingImage)
        assertEquals(listOf(image), received)
    }
}
