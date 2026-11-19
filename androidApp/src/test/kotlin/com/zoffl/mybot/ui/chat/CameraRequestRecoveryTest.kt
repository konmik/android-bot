package com.zoffl.mybot.ui.chat

import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.spyk
import io.mockk.every

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Before
import org.junit.After
import org.junit.Assert.assertEquals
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
    private val store = ViewModelStore()
    private var rejectUri = false

    @Before
    fun mockCameraSharing() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(any(), any(), any()) } answers {
            if (rejectUri) throw SecurityException("Camera sharing is unavailable")
            Uri.parse("content://" + secondArg<String>() + "/" + thirdArg<File>().name)
        }
    }
    private fun captures() = app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }

    @After
    fun releaseCaptures() {
        store.clear()
        Dispatchers.resetMain()
        unmockkStatic(FileProvider::class)
        captures().forEach { it.delete() }
    }

    private fun chat(cameraCaptures: CameraCaptures): ChatViewModel =
        createChatViewModel(SavedStateHandle(), "/projects/current", TestComponents(),
            actions = mockChatActions({}, null, {}), cameraCaptures = cameraCaptures).also { store.put("chat", it) }

    @Test
    fun aRejectedCameraUriDoesNotLeaveACaptureAndAnotherRequestCanSucceed() = runTest {
        val model = chat(CameraCaptures(app))
        rejectUri = true
        assertNull(model.prepareCameraCapture())
        assertTrue(model.state.value.composer.attachmentMenu.error.orEmpty().isNotBlank())
        assertTrue(captures().isEmpty())
        rejectUri = false
        val capture = requireNotNull(model.prepareCameraCapture())
        assertEquals(listOf(File(capture.path)), captures())
        model.onCameraResult(capture.path, false, capture.clearId)
        assertTrue(captures().isEmpty())
    }

    @Test
    fun anUnavailableCacheDirectoryReportsFailureWithoutRequestingTheCamera() = runTest {
        val obstruction = File(app.cacheDir, "blocked-cache").apply { writeText("occupied") }
        val context = spyk(ContextWrapper(app))
        every { context.cacheDir } returns obstruction
        try {
            val model = chat(CameraCaptures(context))
            assertNull(model.prepareCameraCapture())
            assertTrue(model.state.value.composer.attachmentMenu.error.orEmpty().isNotBlank())
            assertEquals("occupied", obstruction.readText())
            assertTrue(captures().isEmpty())
        } finally {
            obstruction.delete()
        }
    }

}
