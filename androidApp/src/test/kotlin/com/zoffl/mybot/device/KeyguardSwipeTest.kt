package com.zoffl.mybot.device

import android.view.InputEvent
import io.mockk.mockk
import io.mockk.every
import android.app.Application
import android.util.DisplayMetrics
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.ScreenUnlock
import com.zoffl.mybot.gateway.device.injectKeyguardSwipe

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [37])
class KeyguardSwipeTest {
    @Test
    fun completedSwipeReleasesItsTouchWithUp() {
        val sent = mutableListOf<Touch>()
        swipe(sent).assertSuccess()
        assertEquals(MotionEvent.ACTION_DOWN, sent.first().action)
        assertEquals(MotionEvent.ACTION_UP, sent.last().action)
        assertTrue(sent.any { it.action == MotionEvent.ACTION_MOVE })
        assertFalse(sent.any { it.action == MotionEvent.ACTION_CANCEL })
        assertTrue(sent.all { it.source == InputDevice.SOURCE_TOUCHSCREEN && it.x == 540f })
        assertTrue(sent.first().y > sent.last().y)
        assertTrue(sent.all { it.y in 0f..2400f })
        assertEquals(1, sent.map { it.downTime }.distinct().size)
        assertTrue(sent.zipWithNext().all { (first, second) -> first.eventTime <= second.eventTime })
    }

    @Test
    fun cancellationBeforeStartingDoesNotCancelSomeoneElsesTouch() {
        val sent = mutableListOf<Touch>()
        val failure = DeviceError("screen_unlock_failed", "Owner closed")
        assertSame(failure, swipe(sent, checkActive = { Result.Failure(failure) }).assertFailure())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun moveFailureCancelsTheHeldTouchAndPreservesTheFailure() {
        val sent = mutableListOf<Touch>()
        val failure = DeviceError("screen_unlock_failed", "Move rejected")
        val result = swipe(sent, onSend = {
            if (it.action == MotionEvent.ACTION_MOVE) Result.Failure(failure) else Result.Success(Unit)
        })
        assertSame(failure, result.assertFailure())
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL), sent.map { it.action })
        assertEquals(sent[1].y, sent.last().y, 0f)
    }

    @Test
    fun aRejectedUpStillSendsCancelBecauseItsAcknowledgementIsUncertain() {
        val sent = mutableListOf<Touch>()
        val failure = DeviceError("screen_unlock_failed", "Up rejected")
        assertSame(failure, swipe(sent, onSend = {
            if (it.action == MotionEvent.ACTION_UP) Result.Failure(failure) else Result.Success(Unit)
        }).assertFailure())
        assertEquals(MotionEvent.ACTION_UP, sent[sent.lastIndex - 1].action)
        assertEquals(MotionEvent.ACTION_CANCEL, sent.last().action)
    }

    @Test
    fun aRejectedDownAlsoCancelsAnUncertainInjection() {
        val sent = mutableListOf<Touch>()
        val failure = DeviceError("screen_unlock_failed", "Down timed out")
        assertSame(failure, swipe(sent, onSend = {
            if (it.action == MotionEvent.ACTION_DOWN) Result.Failure(failure) else Result.Success(Unit)
        }).assertFailure())
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), sent.map { it.action })
    }

    @Test
    fun cancellationAfterDownUsesTheRawSenderToReleaseTouch() {
        val sent = mutableListOf<Touch>()
        val cancelled = AtomicBoolean()
        val failure = DeviceError("screen_unlock_failed", "Owner closed")
        val result = swipe(sent, checkActive = {
            if (cancelled.get()) Result.Failure(failure) else Result.Success(Unit)
        }, onSend = {
            if (it.action == MotionEvent.ACTION_DOWN) cancelled.set(true)
            Result.Success(Unit)
        })
        assertSame(failure, result.assertFailure())
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), sent.map { it.action })
    }

    @Test
    fun interruptedNativeWaitingReleasesTouchAndReturnsTheNativeFailure() {
        val sent = mutableListOf<Touch>()
        val failure = swipe(sent, pause = { throw InterruptedException("Gesture thread stopped") }).assertFailure()
        assertEquals("screen_unlock_failed", failure.code)
        assertEquals("Gesture thread stopped", failure.message)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), sent.map { it.action })
    }

    @Test
    fun nativeInjectionExceptionsReleaseTouchAndReturnTheFailure() {
        val sent = mutableListOf<Touch>()
        val failure = swipe(sent, onSend = {
            if (it.action == MotionEvent.ACTION_MOVE) throw IOException("Input service disconnected")
            Result.Success(Unit)
        }).assertFailure()
        assertEquals("screen_unlock_failed", failure.code)
        assertEquals("Input service disconnected", failure.message)
        assertEquals(MotionEvent.ACTION_CANCEL, sent.last().action)
    }

    @Test
    fun cancellationCleanupFailureIsLoggedWithoutReplacingThePrimaryFailure() {
        val sent = mutableListOf<Touch>()
        val primary = DeviceError("screen_unlock_failed", "Move rejected")
        val cleanup = DeviceError("screen_unlock_failed", "Cancellation rejected")
        assertSame(primary, swipe(sent, onSend = {
            when (it.action) {
                MotionEvent.ACTION_MOVE -> Result.Failure(primary)
                MotionEvent.ACTION_CANCEL -> Result.Failure(cleanup)
                else -> Result.Success(Unit)
            }
        }).assertFailure())
        assertEquals(MotionEvent.ACTION_CANCEL, sent.last().action)
        assertTrue(ShadowLog.getLogsForTag("ScreenUnlock").any { it.type == Log.WARN && it.msg.contains(cleanup.message) })
    }

    @Test
    fun nativeCleanupExceptionsAreLoggedWithoutReplacingThePrimaryFailure() {
        val sent = mutableListOf<Touch>()
        val primary = DeviceError("screen_unlock_failed", "Move rejected")
        val cleanup = IOException("Input cancellation unavailable")
        assertSame(primary, swipe(sent, onSend = {
            when (it.action) {
                MotionEvent.ACTION_MOVE -> Result.Failure(primary)
                MotionEvent.ACTION_CANCEL -> throw cleanup
                else -> Result.Success(Unit)
            }
        }).assertFailure())
        assertEquals(MotionEvent.ACTION_CANCEL, sent.last().action)
        assertTrue(ShadowLog.getLogsForTag("ScreenUnlock").any { it.throwable === cleanup })
    }

    @Test
    fun coroutineCancellationRemainsCancellationAfterTouchIsReleased() {
        val sent = mutableListOf<Touch>()
        val cancelled = CancellationException("Owner closed")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            swipe(sent, pause = { throw cancelled }).assertSuccess()
        })
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), sent.map { it.action })
    }

    @Test
    fun interruptionAfterSuccessfulUpDoesNotCancelACompletedGesture() {
        val sent = mutableListOf<Touch>()
        swipe(sent, pause = {
            if (sent.last().action == MotionEvent.ACTION_UP) throw InterruptedException("Owner stopped")
            ShadowSystemClock.advanceBy(Duration.ofMillis(it))
        }).assertFailure()
        assertEquals(MotionEvent.ACTION_UP, sent.last().action)
        assertFalse(sent.any { it.action == MotionEvent.ACTION_CANCEL })
    }

    @Test
    fun nativeReflectionFailuresWithoutAMessageReturnThePublicFallback() {
        val sent = mutableListOf<Touch>()
        val failure = swipe(sent, onSend = {
            if (it.action == MotionEvent.ACTION_MOVE) throw InvocationTargetException(IOException("Input service disconnected"))
            Result.Success(Unit)
        }).assertFailure()
        assertEquals("screen_unlock_failed", failure.code)
        assertEquals("Screen unlock was not confirmed.", failure.message)
        assertEquals(MotionEvent.ACTION_CANCEL, sent.last().action)
    }

    @Test
    fun cancellationFromTheNativeCleanupRemainsCancellation() {
        val sent = mutableListOf<Touch>()
        val cancelled = CancellationException("Native owner closed")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            swipe(sent, onSend = {
                when (it.action) {
                    MotionEvent.ACTION_MOVE -> Result.Failure(DeviceError("screen_unlock_failed", "Move rejected"))
                    MotionEvent.ACTION_CANCEL -> throw cancelled
                    else -> Result.Success(Unit)
                }
            }).assertSuccess()
        })
        assertEquals(MotionEvent.ACTION_CANCEL, sent.last().action)
    }

    private fun swipe(
        sent: MutableList<Touch>,
        checkActive: () -> Result<Unit, DeviceError> = { Result.Success(Unit) },
        onSend: (MotionEvent) -> Result<Unit, DeviceError> = { Result.Success(Unit) },
        pause: (Long) -> Unit = { ShadowSystemClock.advanceBy(Duration.ofMillis(it)) },
    ): Result<Unit, DeviceError> {
        val active = mockk<() -> Result<Unit, DeviceError>>()
        every { active() } answers { checkActive() }
        val send = mockk<(InputEvent) -> Result<Unit, DeviceError>>()
        every { send(any<InputEvent>()) } answers {
            val event = firstArg<InputEvent>() as MotionEvent
            sent.add(Touch(event.action, event.x, event.y, event.source, event.downTime, event.eventTime))
            onSend(event)
        }
        val wait = mockk<(Long) -> Unit>()
        every { wait(any<Long>()) } answers { pause(firstArg()) }
        return injectKeyguardSwipe(DisplayMetrics().apply {
            widthPixels = 1080
            heightPixels = 2400
        }, active, send, wait)
    }

    private data class Touch(val action: Int, val x: Float, val y: Float, val source: Int, val downTime: Long, val eventTime: Long)
}
