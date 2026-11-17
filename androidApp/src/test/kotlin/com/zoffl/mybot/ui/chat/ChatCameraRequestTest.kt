package com.zoffl.mybot.ui.chat

import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.every

import com.zoffl.mybot.result.assertSuccess


import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.stateful.chat.mockChatActions

import android.app.Application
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
    fun consumingTheCameraRequestPreservesItsCaptureForTheRestoredResult() {
        val saved = SavedStateHandle()
        val model = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        val app = RuntimeEnvironment.getApplication()
        val existing = app.cacheDir.listFiles().orEmpty().toSet()

        model.requestCamera(app, "/projects/first")
        val capture = app.cacheDir.listFiles().orEmpty().single { it !in existing && it.name.startsWith("camera-") }

        val request = requireNotNull(model.state.value.assertSuccess().composer.attachmentRequest as? AttachmentRequest.Camera) {
            model.state.value.assertSuccess().composer.attachmentError.orEmpty()
        }
        assertTrue(request.uri.startsWith("content://"))
        model.consumeAttachmentRequest(request)
        assertNull(model.state.value.assertSuccess().composer.attachmentRequest)
        val restored = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        assertNull(restored.state.value.assertSuccess().composer.attachmentRequest)
        assertTrue(capture.isFile)
        restored.cameraResult(false)
        assertFalse(capture.exists())
    }

    @Test
    fun failedCameraLaunchDeletesTheCaptureAndShowsTheFailure() {
        val saved = SavedStateHandle()
        val model = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        val app = RuntimeEnvironment.getApplication()
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        model.requestCamera(app, "/projects/first")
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
