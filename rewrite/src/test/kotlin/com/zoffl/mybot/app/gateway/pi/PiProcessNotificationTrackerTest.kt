package com.zoffl.mybot.app.gateway.pi

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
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
    fun backgroundStartupStaysVisibleAndReadyIdleHidesAtFiveMinutes() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Starting), tracker.state.value)

        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Starting), tracker.state.value)

        assertTrue(status.tryMarkReady())
        assertFalse(status.tryMarkReady())
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(299999.milliseconds)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun visibleAppStaysHiddenWhileStartingWorkingAndIdle() = runTest {
        val status = PiHostStatusStore()
        status.setAppVisible(true)
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        status.tryMarkReady()
        status.recordSessionBusy("/projects/a/chat", true)
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        status.recordSessionBusy("/projects/a/chat", false)
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun backgroundWorkRestoresNotificationUntilEverySessionFinishes() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        status.recordSessionBusy("/projects/a/chat", true)
        status.recordSessionBusy("/projects/b/chat", true)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Working), tracker.state.value)
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Working), tracker.state.value)
        status.recordSessionBusy("/projects/a/chat", false)
        runCurrent()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Working), tracker.state.value)

        status.recordSessionBusy("/projects/b/chat", false)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun foregroundReturnHidesImmediatelyAndNextBackgroundGetsANewGracePeriod() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()
        advanceTimeBy(4.minutes)
        runCurrent()
        status.setAppVisible(true)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        status.setAppVisible(false)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(4.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        status.setAppVisible(true)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        status.recordSessionBusy("/projects/a/chat", true)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        status.setAppVisible(false)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Working), tracker.state.value)
        status.recordSessionBusy("/projects/a/chat", false)
        runCurrent()
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun briefForegroundReturnBetweenObservationsStartsAFreshBackgroundGrace() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)

        status.setAppVisible(true)
        status.setAppVisible(false)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(299999.milliseconds)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun repeatedIdleSnapshotsNeitherResetTheDeadlineNorRestoreAfterExpiry() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()
        advanceTimeBy(4.minutes)
        runCurrent()
        repeat(5) { status.recordSessionBusy("/projects/$it/chat", false) }
        runCurrent()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        status.recordSessionBusy("/projects/a/chat", false)
        status.setAppVisible(false)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
    }

    @Test
    fun shortWorkBetweenStateObservationsRestartsTheIdleGraceAndRestoresAfterExpiry() = runTest {
        val status = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(status)
        backgroundScope.launch { tracker.trackNotificationVisibility() }
        status.tryMarkReady()
        runCurrent()
        advanceTimeBy(4.minutes)
        runCurrent()
        status.recordSessionBusy("/projects/a/chat", true)
        status.recordSessionBusy("/projects/a/chat", false)
        runCurrent()
        advanceTimeBy(4.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        status.recordSessionBusy("/projects/a/chat", true)
        status.recordSessionBusy("/projects/a/chat", false)
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Idle), tracker.state.value)
    }

    @Test
    fun unavailableHidesImmediatelyIgnoresLaterUpdatesAndSupportsReset() = runTest {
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
        status.setAppVisible(true)
        status.recordSessionBusy("/projects/a/chat", true)
        runCurrent()
        assertEquals(PiNotificationState.Hidden, tracker.state.value)
        status.resetForStart()
        runCurrent()
        assertEquals(PiNotificationState.Visible(PiNotificationActivity.Starting), tracker.state.value)
    }
}
