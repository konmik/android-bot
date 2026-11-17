package com.zoffl.mybot.ui.chat

import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.spyk
import io.mockk.every
import io.mockk.mockk

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.util.Result
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class CameraRequestRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var rejectUri = false

    @Before
    fun mockCameraSharing() {
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(any(), any(), any()) } answers {
            if (rejectUri) throw SecurityException("Camera sharing is unavailable")
            Uri.parse("content://" + secondArg<String>() + "/" + thirdArg<File>().name)
        }
    }
    private fun captures() = app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }

    @After
    fun releaseCaptures() { unmockkStatic(FileProvider::class); captures().forEach { it.delete() } }

    @Test
    fun anotherCameraRequestCannotReplaceTheCaptureStillAwaitingItsResult() = runTest {
        val saved = SavedStateHandle()
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(mockk()), CameraCaptures(app))
        session.enter()
        assertNotNull(session.requestCamera("/projects/current"))
        val capture = captures().single()
        assertNull(session.requestCamera("/projects/current"))
        assertEquals(listOf(capture), captures())
        session.leave(recreating = true)
        val restored = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(mockk()), CameraCaptures(app))
        restored.enter()
        assertNull(restored.requestCamera("/projects/current"))
        assertEquals(listOf(capture), captures())
        restored.cameraResult(false)
        assertFalse(capture.exists())
        assertNotNull(restored.requestCamera("/projects/current"))
        assertEquals(1, captures().size)
        restored.cameraResult(false)
        assertTrue(captures().isEmpty())
    }

    @Test
    fun aRejectedCameraUriDoesNotLeaveACaptureAndAnotherRequestCanSucceed() = runTest {
        val saved = SavedStateHandle()
        val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(mockk()), CameraCaptures(app))
        rejectUri = true
        assertNull(session.requestCamera("/projects/current"))
        assertTrue(session.state.value.attachmentError.orEmpty().isNotBlank())
        assertTrue(captures().isEmpty())
        rejectUri = false
        assertNotNull(session.requestCamera("/projects/current"))
        assertEquals(1, captures().size)
        session.cameraResult(false)
        assertTrue(captures().isEmpty())
    }

    @Test
    fun anUnavailableCacheDirectoryReportsFailureWithoutRequestingTheCamera() = runTest {
        val obstruction = File(app.cacheDir, "blocked-cache").apply { writeText("occupied") }
        val context = spyk(ContextWrapper(app))
        every { context.cacheDir } returns obstruction
        try {
            val saved = SavedStateHandle()
            val session = ChatAttachmentSession(saved, "/projects/current", backgroundScope, ChatDraft(saved), Result.Success(mockk()), CameraCaptures(context))
            assertNull(session.requestCamera("/projects/current"))
            assertTrue(session.state.value.attachmentError.orEmpty().isNotBlank())
            assertEquals("occupied", obstruction.readText())
            assertTrue(captures().isEmpty())
        } finally {
            obstruction.delete()
        }
    }

}
