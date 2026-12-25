package com.zoffl.android.bot.ui.chat

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.gateway.chat.CameraCaptures
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createChatViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentFailureTest {
    @get:Rule val directory = TemporaryFolder()
    private val image = ChatImage("/sessions/current/attachments/image.png", "image/png")
    private val store = ViewModelStore()

    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun chat(importAttachment: suspend (Uri) -> Result<ChatImage, String>): ChatViewModel =
        createChatViewModel(SavedStateHandle(), "/projects/current", TestComponents(),
            actions = mockChatActions({}, null, {}), importAttachment = importAttachment,
            cameraCaptures = CameraCaptures(mockk { every { cacheDir } returns directory.root }, mockDispatchers(Dispatchers.Unconfined)))
            .also { store.put("chat", it) }

    @Test
    fun aFailedImportRemovesItsIntermediateAndAllowsAnotherImage() = runTest {
        val intermediate = directory.newFile()
        val picked = Uri.parse("content://fixture/image.png")
        val model = chat { uri ->
            when (uri) {
                Uri.fromFile(intermediate) -> Result.Failure("Image could not be decoded")
                picked -> Result.Success(image)
                else -> error("Unexpected image URI")
            }
        }
        assertEquals("Image could not be decoded", model.importCameraCapture(intermediate.name).assertFailure())
        assertFalse(intermediate.exists())
        assertEquals(image, model.importAttachment(picked).assertSuccess())
    }

    @Test
    fun anUnexpectedImportFailureStillReleasesTheIntermediateFile() = runTest {
        val intermediate = directory.newFile()
        val model = chat { throw IllegalStateException("Disk full") }
        val failure = runCatching { model.importCameraCapture(intermediate.name) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertFalse(intermediate.exists())
    }

    @Test
    fun cancellingACameraImportDeletesItsIntermediateFile() = runTest {
        val intermediate = directory.newFile()
        var cancelled = false
        val model = chat {
            try { awaitCancellation() } finally { cancelled = true }
        }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { model.importCameraCapture(intermediate.name) }
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertFalse(intermediate.exists())
    }
}
