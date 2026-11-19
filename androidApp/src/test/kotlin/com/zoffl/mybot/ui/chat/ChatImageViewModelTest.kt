package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.fixtures.fixtureImage
import com.zoffl.mybot.util.Result
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatImageViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun imagesRemainOwnedByTheViewModelWhenTheLastConsumerLeaves() = runTest(dispatcher) {
        val first = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        first.eraseColor(Color.RED)
        var loads = 0
        val model = fixtureImage { loads++; Result.Success(first) }
        assertEquals(0, loads)
        assertTrue(model.state.value.isLoadingImage)
        val preview = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        val published = model.state.value.bitmap!!
        assertFalse(model.state.value.isLoadingImage)
        assertFalse(published.asAndroidBitmap().isMutable)
        first.eraseColor(Color.BLUE)
        assertEquals(Color.RED, published.asAndroidBitmap().getPixel(0, 0))
        val duplicate = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        preview.cancel()
        runCurrent()
        assertEquals(1, loads)
        assertSame(published, model.state.value.bitmap)
        duplicate.cancel()
        runCurrent()
        assertSame(published, model.state.value.bitmap)
        val reopened = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertEquals(1, loads)
        assertSame(published, model.state.value.bitmap)
        reopened.cancel()
        runCurrent()
        assertSame(published, model.state.value.bitmap)
    }

    @Test
    fun leavingTheImageKeepsDecodingUntilTheViewModelIsCleared() = runTest(dispatcher) {
        var loads = 0
        var cancellations = 0
        val model = fixtureImage {
            loads++
            try { awaitCancellation() }
            finally { cancellations++ }
        }
        val store = ViewModelStore()
        store.put("image", model)
        val preview = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertEquals(1, loads)
        preview.cancel()
        runCurrent()
        assertEquals(0, cancellations)
        assertNull(model.state.value.bitmap?.asAndroidBitmap())
        val reopened = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertEquals(1, loads)
        reopened.cancel()
        runCurrent()
        assertEquals(0, cancellations)
        store.clear()
        runCurrent()
        assertEquals(1, cancellations)
    }
    @Test
    fun failedDecodingEndsLoadingAndPublishesTheImageError() = runTest(dispatcher) {
        val model = fixtureImage { Result.Failure("Unreadable bitmap") }
        val preview = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertFalse(model.state.value.isLoadingImage)
        assertNull(model.state.value.bitmap)
        assertEquals("Could not load image.", model.state.value.error)
        preview.cancel()
        runCurrent()
    }

    @Test
    fun aDecoderExceptionEndsLoadingWithoutPublishingAnImage() = runTest(dispatcher) {
        val store = ViewModelStore()
        val model = fixtureImage { throw IllegalStateException("Decoder unavailable") }
        store.put("image", model)
        try {
            runCurrent()
            assertFalse(model.state.value.isLoadingImage)
            assertNull(model.state.value.bitmap)
            assertEquals("Could not load image.", model.state.value.error)
        } finally { store.clear() }
    }

}
