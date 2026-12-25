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
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.ui.TestComponentState
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createChatViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class ChatAttachmentLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")
    private val store = ViewModelStore()

    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun cameraImportDeletesTheTemporaryCaptureAfterSucceeding() = runTest {
        val capture = temporary.newFile("capture.jpg")
        val components = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first"))))
        val cameraCaptures = CameraCaptures(mockk { every { cacheDir } returns temporary.root }, mockDispatchers(Dispatchers.Unconfined))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", components,
            actions = mockChatActions({}, null, {}), importAttachment = {
                assertEquals(Uri.fromFile(capture), it)
                Result.Success(image)
            }, cameraCaptures = cameraCaptures).also { store.put("chat", it) }

        assertEquals(image, model.importCameraCapture(capture.name).assertSuccess())
        assertFalse(capture.exists())
    }

    @Test
    fun suspendedSessionRejectsAttachmentImportWithoutReading() = runTest {
        val picked = Uri.parse("content://fixture/image.png")
        val session = MutableStateFlow(ProjectSessionState("first", "/projects/first",
            ChatState.Ready(ChatConversationData(cwd = "/projects/first")), availability = SessionAvailability.Suspended))
        var loads = 0
        val components = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first"))))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", components,
            actions = mockChatActions({}, null, {}), chat = Result.Success(session),
            importAttachment = { loads++; Result.Success(image) }).also { store.put("chat", it) }

        model.importAttachment(picked).assertFailure()
        assertEquals(0, loads)
    }
}
