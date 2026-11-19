package com.zoffl.mybot.ui.chat

import io.mockk.mockk
import io.mockk.every

import com.zoffl.mybot.gateway.chat.StoredChatImages

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatPickerResultTest {
    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun aDeliveredPickerResultReportsItsImportFailure() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://picker/photo")
        val input = ImageReadScenario()
        shadowOf(app.contentResolver).registerInputStream(uri, input.mock)
        val images = StoredChatImages(app, ioDispatcher = StandardTestDispatcher(testScheduler))
        val saved = SavedStateHandle()
        val store = ViewModelStore()
        try {
            val model = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}), importAttachment = { images.import("first", it) })
            store.put("chat", model)
            model.onChatContentShown()

            model.onImagePicked(uri, null)
            runCurrent()
            assertEquals(1, input.reads)
            assertEquals("Image unavailable", model.state.value.composer.attachmentMenu.error)
            assertFalse(model.state.value.composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing)
        } finally { store.clear() }
    }

    @Test
    fun aPickerLaunchFailureShowsItsError() = runTest {
        val store = ViewModelStore()
        try {
            val model = createChatViewModel(SavedStateHandle(), "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
            store.put("chat", model)
            model.onChatContentShown()
            model.onImagePickerLaunchFailed("Picker unavailable")
            runCurrent()

            assertEquals("Picker unavailable", model.state.value.composer.attachmentMenu.error)
        } finally { store.clear() }
    }

    @Test
    fun anInactiveChatIgnoresALatePickerResult() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://picker/photo")
        val input = ImageReadScenario()
        shadowOf(app.contentResolver).registerInputStream(uri, input.mock)
        val images = StoredChatImages(app, ioDispatcher = StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = createChatViewModel(SavedStateHandle(), "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}), importAttachment = { images.import("first", it) })
            store.put("chat", model)
            model.onChatContentShown()
            model.onChatContentDisposed(discardDraft = true)
            model.onImagePicked(uri, null)
            runCurrent()

            assertEquals(0, input.reads)
            assertNull(model.state.value.composer.attachmentMenu.error)
        } finally { store.clear() }
    }

    private class ImageReadScenario {
        var reads = 0
            private set
        val mock = mockk<InputStream> {
            every { read() } answers {
                reads++
                throw IOException("Image unavailable")
            }
            every { read(any<ByteArray>()) } answers {
                reads++
                throw IOException("Image unavailable")
            }
            every { read(any<ByteArray>(), any(), any()) } answers {
                reads++
                throw IOException("Image unavailable")
            }
            every { close() } returns Unit
        }
    }
}
