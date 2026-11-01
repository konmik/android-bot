package com.zoffl.mybot.ui.chat

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatImages
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = CameraRequestRecoveryTest.NativeApplication::class,
    shadows = [CameraRequestRecoveryTest.NativeFileProvider::class])
@OptIn(ExperimentalCoroutinesApi::class)
class CameraRequestRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication
    private fun captures() = app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }

    @After
    fun releaseCaptures() { captures().forEach { it.delete() } }

    @Test
    fun anotherCameraRequestCannotReplaceTheCaptureStillAwaitingItsResult() = runTest {
        val saved = SavedStateHandle()
        val session = ChatAttachmentSession(saved, "current", backgroundScope, {})
        val images = ChatImages(app, ioDispatcher = StandardTestDispatcher(testScheduler))
        session.enter()
        session.requestCamera(app, "current")
        val request = requireNotNull(session.state.value.attachmentRequest)
        val capture = captures().single()
        session.consumeAttachmentRequest(request)
        session.requestCamera(app, "current")
        assertNull(session.state.value.attachmentRequest)
        assertEquals(listOf(capture), captures())
        session.leave(recreating = true)
        val restored = ChatAttachmentSession(saved, "current", backgroundScope, {})
        restored.enter()
        restored.requestCamera(app, "current")
        assertNull(restored.state.value.attachmentRequest)
        assertEquals(listOf(capture), captures())
        restored.cameraResult(false, images)
        assertFalse(capture.exists())
        restored.requestCamera(app, "current")
        assertNotNull(restored.state.value.attachmentRequest)
        assertEquals(1, captures().size)
        restored.cameraResult(false, images)
        assertTrue(captures().isEmpty())
    }

    @Test
    fun aRejectedCameraUriDoesNotLeaveACaptureAndAnotherRequestCanSucceed() = runTest {
        val session = ChatAttachmentSession(SavedStateHandle(), "current", backgroundScope, {})
        val images = ChatImages(app, ioDispatcher = StandardTestDispatcher(testScheduler))
        app.rejectUri = true
        session.requestCamera(app, "current")
        assertNull(session.state.value.attachmentRequest)
        assertTrue(session.state.value.attachmentError.orEmpty().isNotBlank())
        assertTrue(captures().isEmpty())
        app.rejectUri = false
        session.requestCamera(app, "current")
        assertNotNull(session.state.value.attachmentRequest)
        assertEquals(1, captures().size)
        session.cameraResult(false, images)
        assertTrue(captures().isEmpty())
    }

    @Test
    fun anUnavailableCacheDirectoryReportsFailureWithoutRequestingTheCamera() = runTest {
        val obstruction = File(app.cacheDir, "blocked-cache").apply { writeText("occupied") }
        val context = object : ContextWrapper(app) {
            override fun getCacheDir(): File = obstruction
        }
        try {
            val session = ChatAttachmentSession(SavedStateHandle(), "current", backgroundScope, {})
            session.requestCamera(context, "current")
            assertNull(session.state.value.attachmentRequest)
            assertTrue(session.state.value.attachmentError.orEmpty().isNotBlank())
            assertEquals("occupied", obstruction.readText())
            assertTrue(captures().isEmpty())
        } finally {
            obstruction.delete()
        }
    }

    class NativeApplication : Application() {
        var rejectUri = false
    }

    @Implements(FileProvider::class)
    class NativeFileProvider {
        companion object {
            @JvmStatic
            @Implementation
            fun getUriForFile(context: Context, authority: String, file: File): Uri {
                if ((context.applicationContext as NativeApplication).rejectUri) throw SecurityException("Camera sharing is unavailable")
                return Uri.parse("content://$authority/${file.name}")
            }
        }
    }
}
