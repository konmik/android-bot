package com.zoffl.android.bot.ui.chat

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.gateway.chat.CameraCaptures
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createChatViewModel
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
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
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        unmockkStatic(FileProvider::class)
        Dispatchers.resetMain()
    }

    @Test
    fun creatingACameraCapturePreparesAContentUriInCache() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val cameraCaptures = CameraCaptures(app, mockDispatchers(Dispatchers.Unconfined))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", TestComponents(),
            actions = mockChatActions({}, null, {}), cameraCaptures = cameraCaptures)

        val capture = model.createCameraCapture().assertSuccess()
        val file = File(app.cacheDir, capture.id)

        assertEquals("content", capture.uri.scheme)
        assertEquals(file.name, capture.uri.lastPathSegment)
        assertTrue(file.isFile)
    }

    @Test
    fun creatingACameraCaptureRemovesAbandonedCaptureFiles() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val cameraCaptures = CameraCaptures(app, mockDispatchers(Dispatchers.Unconfined))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", TestComponents(),
            actions = mockChatActions({}, null, {}), cameraCaptures = cameraCaptures)

        val abandoned = model.createCameraCapture().assertSuccess()
        val abandonedFile = File(app.cacheDir, abandoned.id)
        assertTrue(abandonedFile.isFile)

        val replacement = model.createCameraCapture().assertSuccess()
        val replacementFile = File(app.cacheDir, replacement.id)
        assertFalse(abandonedFile.exists())
        assertTrue(replacementFile.isFile)
    }
}
