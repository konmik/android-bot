package com.zoffl.mybot.ui.chat

import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.every



import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions

import android.app.Application
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.chat.CameraCaptures
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatCameraRequestTest {
    @Before
    fun setUp() {
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(any(), any(), any()) } answers {
            Uri.parse("content://" + secondArg<String>() + "/" + thirdArg<File>().name)
        }
 Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { unmockkStatic(FileProvider::class); Dispatchers.resetMain() }

    @Test
    fun preparingTheCameraLaunchReturnsTheCaptureForTheRestoredResult() {
        val app = RuntimeEnvironment.getApplication()
        val cameraCaptures = CameraCaptures(app)
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}), cameraCaptures = cameraCaptures)

        val capture = requireNotNull(model.prepareCameraCapture()) {
            model.state.value.composer.attachmentMenu.error.orEmpty()
        }
        val file = File(capture.path)

        assertEquals("content", capture.uri.scheme)
        assertEquals(file.name, capture.uri.lastPathSegment)
        val restored = createChatViewModel(SavedStateHandle(), "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}), cameraCaptures = cameraCaptures)
        assertTrue(file.isFile)
        restored.onCameraResult(capture.path, false, capture.clearId)
        assertFalse(file.exists())
    }

    @Test
    fun clearingChatDeletesTheCaptureRestoredByTheLauncher() {
        val cameraCaptures = CameraCaptures(RuntimeEnvironment.getApplication())
        val saved = SavedStateHandle()
        val cwd = "/projects/first"
        val components = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = cwd)))
        val session = mockChatActions({}, null, {}, control = { true })
        val model = createChatViewModel(saved, cwd, components, actions = session, cameraCaptures = cameraCaptures)
        val capture = requireNotNull(model.prepareCameraCapture())
        val file = File(capture.path)
        val restored = createChatViewModel(saved, cwd, components, actions = session, cameraCaptures = cameraCaptures)
        restored.restoreCameraCapture(capture.path, capture.clearId)
        assertTrue(file.isFile)

        restored.clearChat()

        assertFalse(file.exists())
    }

    @Test
    fun failedCameraLaunchDeletesTheCaptureAndShowsTheFailure() {
        val saved = SavedStateHandle()
        val app = RuntimeEnvironment.getApplication()
        val model = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}), cameraCaptures = CameraCaptures(app))
        val capture = requireNotNull(model.prepareCameraCapture()) {
            model.state.value.composer.attachmentMenu.error.orEmpty()
        }

        model.onCameraLaunchFailed(capture.path, "Camera unavailable")

        assertFalse(File(capture.path).exists())
        assertEquals("Camera unavailable", model.state.value.composer.attachmentMenu.error)
    }
}
