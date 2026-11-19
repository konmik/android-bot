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
class ChatAttachmentLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")

    @Test
    fun discardingAttachmentsKeepsTheCurrentScreenLifecycleAndDropsPendingCaptures() = runTest {
        val saved = SavedStateHandle()
        val attachments = mutableListOf<ChatImage>()
        val picked = Uri.parse("content://fixture/image.png")
        var loads = 0
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(picked) } coAnswers { loads++; Result.Success(image) }
        }
        val session = ChatAttachmentSession(saved, "/projects/first", backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.leave()
        session.discard()
        session.beginPicker("/projects/first")
        session.pickedImage(picked) { attachments += it }
        runCurrent()
        assertEquals(0, loads)
        assertTrue(attachments.isEmpty())
        session.enter()
        val capture = temporary.newFile("discarded-capture.jpg")
        session.beginCamera(capture.absolutePath, "/projects/first")
        session.beginPicker("/projects/first")
        session.discard()
        assertFalse(capture.exists())
        assertNull(session.takePickerCwd())
        assertNull(session.takeCameraCapture())
        session.beginPicker("/projects/first")
        session.pickedImage(picked) { attachments += it }
        runCurrent()
        assertEquals(1, loads)
        assertEquals(listOf(image), attachments)
    }

    @Test
    fun anInactiveOrDifferentConversationCannotReceiveAnImage() = runTest {
        val firstSaved = SavedStateHandle()
        val secondSaved = SavedStateHandle()
        val firstAttachments = mutableListOf<ChatImage>()
        val secondAttachments = mutableListOf<ChatImage>()
        val picked = Uri.parse("content://fixture/image.png")
        var loads = 0
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(picked) } coAnswers { loads++; Result.Success(image) }
        }
        val first = ChatAttachmentSession(firstSaved, "/projects/first", backgroundScope, Result.Success(conversation), mockk())
        val second = ChatAttachmentSession(secondSaved, "/projects/second", backgroundScope, Result.Success(conversation), mockk())
        second.enter()
        first.beginPicker("/projects/first")
        first.pickedImage(picked) { firstAttachments += it }
        second.beginPicker("/projects/first")
        second.pickedImage(picked) { secondAttachments += it }
        runCurrent()

        assertEquals(0, loads)
        assertTrue(firstAttachments.isEmpty())
        assertTrue(secondAttachments.isEmpty())
        assertNull(first.state.value.attachmentError)
        assertNull(second.state.value.attachmentError)
    }

    @Test
    fun recreatingDuringImportKeepsTheCameraImportAndItsResult() = runTest {
        val capture = temporary.newFile("recreated-capture.jpg")
        val imported = CompletableDeferred<ChatImage>()
        val saved = SavedStateHandle()
        val attachments = mutableListOf<ChatImage>()
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(capture)) } coAnswers { Result.Success(imported.await()) }
        }
        val session = ChatAttachmentSession(saved, "/projects/first", backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.beginCamera(capture.path, "/projects/first")
        session.cameraResult(true) { attachments += it }
        session.leave(recreating = true)
        runCurrent()

        assertTrue(capture.exists())
        assertTrue(session.state.value.importingImage)
        session.enter()
        imported.complete(image)
        runCurrent()

        assertEquals(listOf(image), attachments)
        assertFalse(session.state.value.importingImage)
        assertFalse(capture.exists())
    }

    @Test
    fun leavingDuringImportRemovesTheCameraIntermediateAndReleasesTheComposer() = runTest {
        val capture = temporary.newFile("capture.jpg")
        val saved = SavedStateHandle()
        val attachments = mutableListOf<ChatImage>()
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(Uri.fromFile(capture)) } coAnswers { awaitCancellation() }
        }
        val session = ChatAttachmentSession(saved, "/projects/first", backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.beginCamera(capture.path, "/projects/first")
        session.cameraResult(true) { attachments += it }
        session.leave()
        runCurrent()

        assertFalse(capture.exists())
        assertFalse(session.state.value.importingImage)
        assertTrue(attachments.isEmpty())
    }

    @Test
    fun anOldImportCannotChangeTheReopenedComposersBusyStateOrImages() = runTest {
        val old = CompletableDeferred<ChatImage>()
        val current = CompletableDeferred<ChatImage>()
        val saved = SavedStateHandle()
        val attachments = mutableListOf<ChatImage>()
        val previousUri = Uri.parse("content://fixture/old.png")
        val currentUri = Uri.parse("content://fixture/current.png")
        val conversation = mockk<ProjectSession> {
            coEvery { importImage(previousUri) } coAnswers { withContext(NonCancellable) { Result.Success(old.await()) } }
            coEvery { importImage(currentUri) } coAnswers { Result.Success(current.await()) }
        }
        val session = ChatAttachmentSession(saved, "/projects/first", backgroundScope, Result.Success(conversation), mockk())
        session.enter()
        session.beginPicker("/projects/first")
        session.pickedImage(previousUri) { attachments += it }
        runCurrent()
        session.leave()
        session.enter()
        session.beginPicker("/projects/first")
        session.pickedImage(currentUri) { attachments += it }
        runCurrent()
        old.complete(ChatImage("/sessions/first/attachments/stale.png", "image/png"))
        runCurrent()

        assertTrue(session.state.value.importingImage)
        assertTrue(attachments.isEmpty())

        current.complete(image)
        runCurrent()
        assertFalse(session.state.value.importingImage)
        assertEquals(listOf(image), attachments)
    }
}
