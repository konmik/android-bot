package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.BuildConfig
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiProcessNotificationTrackerTest {
    @Test
    fun staysVisibleWhileStartingAndHidesAfterInactivityWhenReady() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        assertTrue(status.tryMarkReady())
        assertFalse(status.tryMarkReady())
        runCurrent()
        advanceTimeBy((BuildConfig.PI_PROCESS_INACTIVITY_TIMEOUT_SECONDS - 60).seconds)
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun resetsInactivityOnActivityAndRestoresVisibilityAfterHiding() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()

        advanceTimeBy(4.minutes)
        runCurrent()
        status.recordActivity()
        runCurrent()
        advanceTimeBy(4.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        status.recordActivity()
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun staysVisibleWhileAnySessionIsBusyEvenPastTimeout() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()

        status.recordSessionBusy("/projects/a/chat", true)
        status.recordSessionBusy("/projects/b/chat", true)
        runCurrent()

        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        status.recordSessionBusy("/projects/a/chat", false)
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        status.recordSessionBusy("/projects/b/chat", false)
        runCurrent()
        advanceTimeBy(4.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)

        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun hidesImmediatelyOnUnavailableIgnoresSubsequentActivityAndSupportsReset() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.recordSessionBusy("/projects/a/chat", true)
        runCurrent()

        assertTrue(status.tryMarkUnavailable("Host stopped."))
        assertFalse(status.tryMarkUnavailable("Duplicate error."))
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        assertFalse(status.tryMarkReady())
        status.recordActivity()
        status.recordSessionBusy("/projects/a/chat", true)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        status.resetForStart()
        runCurrent()
        assertEquals(PiNotificationState.Visible, tracker.state.value)
    }
}
