package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.assertSuccess


import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.stateful.chat.ChatActions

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
        val app = RuntimeEnvironment.getApplication()
        val existing = app.cacheDir.listFiles().orEmpty().toSet()

        model.requestCamera(app, "first")
        val capture = app.cacheDir.listFiles().orEmpty().single { it !in existing && it.name.startsWith("camera-") }

        val request = requireNotNull(model.state.value.assertSuccess().composer.attachmentRequest as? AttachmentRequest.Camera) {
            model.state.value.assertSuccess().composer.attachmentError.orEmpty()
        }
        assertTrue(request.uri.startsWith("content://"))
        model.consumeAttachmentRequest(request)
        assertNull(model.state.value.assertSuccess().composer.attachmentRequest)
        val restored = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        assertNull(restored.state.value.assertSuccess().composer.attachmentRequest)
        assertTrue(capture.isFile)
        restored.cameraResult(false)
        assertFalse(capture.exists())
    }

    @Test
    fun failedCameraLaunchDeletesTheCaptureAndShowsTheFailure() {
        val saved = SavedStateHandle()
        val model = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        val app = RuntimeEnvironment.getApplication()
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        model.requestCamera(app, "first")
        val capture = app.cacheDir.listFiles().orEmpty().single { it !in existing && it.name.startsWith("camera-") }
        val request = requireNotNull(model.state.value.assertSuccess().composer.attachmentRequest) {
            model.state.value.assertSuccess().composer.attachmentError.orEmpty()
        }
        model.consumeAttachmentRequest(request)

        model.cameraLaunchFailed("Camera unavailable")

        assertFalse(capture.exists())
        assertEquals("Camera unavailable", model.state.value.assertSuccess().composer.attachmentError)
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
