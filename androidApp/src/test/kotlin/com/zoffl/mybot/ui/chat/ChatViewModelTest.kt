package com.zoffl.mybot.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")

    @Test
    fun acceptedImageSubmissionPreservesItsPayloadAndClearsTheComposer() {
        val model = ChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "first")
        model.editPrompt(TextFieldValue("Explain this photo", TextRange(7)))
        val sent = mutableListOf<ChatPrompt>()

        assertTrue(model.submit(ChatState(phase = ChatPhase.Ready), false, { error("Expected image submission") },
            { text, images -> sent.add(ChatPrompt(text, images)); true }))

        assertEquals(listOf(ChatPrompt("Explain this photo", listOf(image))), sent)
        assertEquals("", model.composer.prompt.text)
        assertTrue(model.composer.attachments.isEmpty())
    }

    @Test
    fun rejectedSubmissionKeepsTextSelectionAndAttachmentsForRetry() {
        val model = ChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "first")
        model.editPrompt(TextFieldValue("Keep this draft", TextRange(4, 9)))

        assertFalse(model.submit(ChatState(phase = ChatPhase.Ready), false, {}, { _, _ -> false }))

        assertEquals(TextFieldValue("Keep this draft", TextRange(4, 9)), model.composer.prompt)
        assertEquals(listOf(image), model.composer.attachments)
    }

    @Test
    fun unavailableAndEmptyConversationsDoNotSend() {
        val model = ChatViewModel(SavedStateHandle(), "first")
        val sent = mutableListOf<String>()
        assertFalse(model.submit(ChatState(phase = ChatPhase.Ready), false, sent::add, null))
        model.editPrompt(TextFieldValue("Draft"))
        assertFalse(model.submit(ChatState(phase = ChatPhase.Responding), false, sent::add, null))
        assertFalse(model.submit(ChatState(phase = ChatPhase.Ready), true, sent::add, null))
        model.setDictationBusy(true)
        assertFalse(model.submit(ChatState(phase = ChatPhase.Ready), false, sent::add, null))

        assertTrue(sent.isEmpty())
        assertEquals("Draft", model.composer.prompt.text)
    }

    @Test
    fun restoringADraftPreservesSelectionAndImageReferences() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val original = ChatViewModel(saved, "first")
        original.editPrompt(TextFieldValue("Restored draft", TextRange(12, 3)))

        val restored = ChatViewModel(saved, "first")

        assertEquals(TextFieldValue("Restored draft", TextRange(12, 3)), restored.composer.prompt)
        assertEquals(listOf(image), restored.composer.attachments)
        restored.removeAttachment(image)
        assertTrue(ChatViewModel(saved, "first").composer.attachments.isEmpty())
    }

    @Test
    fun rejectedPromptsRestoreOnlyAnEmptyComposer() {
        val model = ChatViewModel(SavedStateHandle(), "first")
        model.receiveRejectedPrompt(ChatPrompt("Rejected text", listOf(image)))
        assertEquals("Rejected text", model.composer.prompt.text)
        assertEquals(TextRange(13), model.composer.prompt.selection)
        assertEquals(listOf(image), model.composer.attachments)

        model.editPrompt(TextFieldValue("New draft"))
        model.receiveRejectedPrompt(ChatPrompt("Late rejection", emptyList()))
        assertEquals("New draft", model.composer.prompt.text)
    }

    @Test
    fun pendingCameraCaptureSurvivesRecreationAndIsConsumedOnce() {
        val saved = SavedStateHandle()
        ChatViewModel(saved, "first").beginCamera("/cache/capture.jpg", "first")
        val restored = ChatViewModel(saved, "first")

        assertEquals(CameraCapture("/cache/capture.jpg", "first"), restored.takeCameraCapture())
        assertNull(restored.takeCameraCapture())
    }

    @Test
    fun replacingTheCurrentSessionDiscardsItsRetiredDraftAndPendingPicker() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val model = ChatViewModel(saved, "first")
        model.editPrompt(TextFieldValue("Retired draft"))
        model.beginPicker("first")
        model.leave(discardSession = true)

        val retired = ChatViewModel(saved, "first")
        assertEquals("", retired.composer.prompt.text)
        assertTrue(retired.composer.attachments.isEmpty())
        assertNull(retired.takePickerSession())
    }

    @Test
    fun anInactiveOrDifferentConversationCannotReceiveAnImage() = runTest {
        val first = ChatViewModel(SavedStateHandle(), "first")
        val second = ChatViewModel(SavedStateHandle(), "second")
        second.enter()
        var loads = 0
        first.importImage(this, "first") { loads++; ChatImage("/attachments/first.jpg", "image/jpeg") }
        second.importImage(this, "first") { loads++; ChatImage("/attachments/second.jpg", "image/jpeg") }
        runCurrent()

        assertEquals(0, loads)
        assertTrue(first.composer.attachments.isEmpty())
        assertTrue(second.composer.attachments.isEmpty())
        assertNull(first.composer.attachmentError)
        assertNull(second.composer.attachmentError)
    }

    @Test
    fun leavingDuringImportRemovesTheCameraIntermediateAndReleasesTheComposer() = runTest {
        val capture = temporary.newFile("capture.jpg")
        val model = ChatViewModel(SavedStateHandle(), "first")
        model.enter()
        model.importImage(this, "first", capture) { awaitCancellation() }
        model.leave()
        runCurrent()

        assertFalse(capture.exists())
        assertFalse(model.composer.importingImage)
        assertTrue(model.composer.attachments.isEmpty())
    }

    @Test
    fun anOldImportCannotChangeTheReopenedComposersBusyStateOrImages() = runTest {
        val old = CompletableDeferred<ChatImage>()
        val current = CompletableDeferred<ChatImage>()
        val model = ChatViewModel(SavedStateHandle(), "first")
        model.enter()
        model.importImage(this, "first") { withContext(NonCancellable) { old.await() } }
        runCurrent()
        model.leave()
        model.enter()
        model.importImage(this, "first") { current.await() }
        runCurrent()
        old.complete(ChatImage("/sessions/first/attachments/stale.png", "image/png"))
        runCurrent()

        assertTrue(model.composer.importingImage)
        assertTrue(model.composer.attachments.isEmpty())

        current.complete(image)
        runCurrent()
        assertFalse(model.composer.importingImage)
        assertEquals(listOf(image), model.composer.attachments)
    }
}
