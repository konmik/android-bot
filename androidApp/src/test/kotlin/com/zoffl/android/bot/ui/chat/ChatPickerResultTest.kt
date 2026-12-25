package com.zoffl.android.bot.ui.chat

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createChatViewModel
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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
        val images = StoredChatImages(app, dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler)))
        val saved = SavedStateHandle()
        val store = ViewModelStore()
        try {
            val model = createChatViewModel(saved, "/projects/first", TestComponents(),
                actions = mockChatActions({}, null, {}), importAttachment = { images.import("first", it) })
            store.put("chat", model)
            assertEquals("Image unavailable", model.importAttachment(uri).assertFailure())
            assertEquals(1, input.reads)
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
