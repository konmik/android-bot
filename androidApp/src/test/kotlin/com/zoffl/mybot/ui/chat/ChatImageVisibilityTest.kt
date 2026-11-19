package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews
import com.zoffl.mybot.gateway.chat.ChatImagePresentation
import com.zoffl.mybot.gateway.chat.ChatImageRequest
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatImageVisibilityTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val request = ChatImageRequest(ChatImage("fixture", "image/png"))
    private val loaded = ChatImagePresentation.Ready("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
    private val failure = ChatImagePresentation.Failed("Could not load image.")

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun reopeningAnImageUsesThePendingOrCompletedLoad() = runTest(dispatcher) {
        var loads = 0
        val finish = CompletableDeferred<Unit>()
        val model = createModel {
            loads++
            finish.await()
            Result.Success(loaded)
        }
        assertEquals(0, loads)
        assertNull(model.state.value.images[request])
        model.imageVisible(request)
        runCurrent()
        assertEquals(ChatImagePresentation.Loading, model.state.value.images[request])
        model.imageVisible(request)
        runCurrent()
        assertEquals(1, loads)
        finish.complete(Unit)
        runCurrent()
        assertEquals(loaded, model.state.value.images[request])
        model.imageVisible(request)
        runCurrent()
        assertEquals(1, loads)
        assertEquals(loaded, model.state.value.images[request])
    }

    @Test
    fun clearingTheChatViewModelCancelsTheVisibleImageLoad() = runTest(dispatcher) {
        var cancellations = 0
        val model = createModel {
            try { awaitCancellation() }
            finally { cancellations++ }
        }
        model.imageVisible(request)
        runCurrent()
        assertEquals(ChatImagePresentation.Loading, model.state.value.images[request])
        assertEquals(0, cancellations)
        store.clear()
        runCurrent()
        assertEquals(1, cancellations)
    }

    @Test
    fun failedDecodingEndsLoadingAndPublishesTheImageError() = runTest(dispatcher) {
        val model = createModel { Result.Failure(failure.message) }
        model.imageVisible(request)
        runCurrent()
        assertEquals(failure, model.state.value.images[request])
    }

    @Test
    fun aDecoderExceptionEndsLoadingAndPublishesTheImageError() = runTest(dispatcher) {
        val model = createModel { throw IllegalStateException("Decoder unavailable") }
        model.imageVisible(request)
        runCurrent()
        assertEquals(failure, model.state.value.images[request])
    }

    private fun createModel(load: suspend () -> Result<ChatImagePresentation.Ready, String>): ChatViewModel {
        val reader = mockk<CachedChatImagePreviews> {
            coEvery { presentation(request) } coAnswers { load() }
        }
        return createChatViewModel(SavedStateHandle(), "/workspace", TestComponents(),
            actions = mockChatActions({}, null, {}), imagePreviews = reader).also { store.put("chat", it) }
    }
}
