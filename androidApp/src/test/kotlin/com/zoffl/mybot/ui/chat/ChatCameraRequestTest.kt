package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.search.SearchSetupState
import com.zoffl.mybot.search.SearchSettings
import com.zoffl.mybot.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.chat.ChatActions

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [CameraFileProvider::class])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatCameraRequestTest {
    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun consumingTheCameraRequestPreservesItsCaptureForTheRestoredResult() {
        val saved = SavedStateHandle()
        val model = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))

        model.requestCamera(RuntimeEnvironment.getApplication(), "first")

        val request = requireNotNull(model.state.value.composer.attachmentRequest as? AttachmentRequest.Camera) {
            model.state.value.composer.attachmentError.orEmpty()
        }
        assertTrue(request.uri.startsWith("content://"))
        model.consumeAttachmentRequest(request)
        assertNull(model.state.value.composer.attachmentRequest)
        val restored = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        assertNull(restored.state.value.composer.attachmentRequest)
        val capture = requireNotNull(restored.takeCameraCapture())
        assertEquals("first", capture.sessionId)
        assertTrue(File(capture.path).isFile)
        assertNull(restored.takeCameraCapture())
        File(capture.path).delete()
    }

    @Test
    fun failedCameraLaunchDeletesTheCaptureAndShowsTheFailure() {
        val saved = SavedStateHandle()
        val model = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.requestCamera(RuntimeEnvironment.getApplication(), "first")
        val request = requireNotNull(model.state.value.composer.attachmentRequest) {
            model.state.value.composer.attachmentError.orEmpty()
        }
        val path = requireNotNull(saved.get<String>("cameraPath"))
        model.consumeAttachmentRequest(request)

        model.cameraLaunchFailed("Camera unavailable")

        assertFalse(File(path).exists())
        assertNull(model.takeCameraCapture())
        assertEquals("Camera unavailable", model.state.value.composer.attachmentError)
    }
}

@Implements(FileProvider::class)
class CameraFileProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getUriForFile(context: Context, authority: String, file: File): Uri =
            Uri.parse("content://$authority/${file.name}")
    }
}
