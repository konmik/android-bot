package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import android.app.Application
import android.graphics.Bitmap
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
import org.junit.Assert.assertSame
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
    fun imagesRemainWhileVisibleAndAreReleasedAfterTheLastConsumerLeaves() = runTest(dispatcher) {
        val first = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        var loads = 0
        val model = ChatImageViewModel { Result.Success(if (loads++ == 0) first else second) }
        assertEquals(0, loads)
        val preview = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertSame(first, model.state.value.bitmap)
        val duplicate = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        preview.cancel()
        runCurrent()
        assertEquals(1, loads)
        assertSame(first, model.state.value.bitmap)
        duplicate.cancel()
        runCurrent()
        assertNull(model.state.value.bitmap)
        val reopened = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertEquals(2, loads)
        assertSame(second, model.state.value.bitmap)
        reopened.cancel()
        runCurrent()
        assertNull(model.state.value.bitmap)
    }

    @Test
    fun leavingTheImageCancelsAnUnfinishedDecodeAndReenteringRestartsIt() = runTest(dispatcher) {
        var loads = 0
        var cancellations = 0
        val model = ChatImageViewModel {
            loads++
            try { awaitCancellation() }
            finally { cancellations++ }
        }
        val preview = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertEquals(1, loads)
        preview.cancel()
        runCurrent()
        assertEquals(1, cancellations)
        assertNull(model.state.value.bitmap)
        val reopened = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect() }
        runCurrent()
        assertEquals(2, loads)
        reopened.cancel()
        runCurrent()
        assertEquals(2, cancellations)
    }
}
