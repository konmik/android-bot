package com.zoffl.android.bot.crashlytics

import android.app.Application
import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlin.coroutines.cancellation.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CrashReporterTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        mockkStatic(FirebaseApp::class)
        mockkStatic(FirebaseCrashlytics::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(FirebaseApp::class, FirebaseCrashlytics::class)
    }

    private fun initializedCrashlytics(): FirebaseCrashlytics {
        val crashlytics = mockk<FirebaseCrashlytics>(relaxed = true)
        every { FirebaseApp.getApps(context) } returns listOf(mockk())
        every { FirebaseCrashlytics.getInstance() } returns crashlytics
        return crashlytics
    }

    @Test
    fun recordSanitizesStackTracesAndCauseChainWithoutRawMessages() {
        val crashlytics = initializedCrashlytics()
        val captured = slot<Throwable>()
        every { crashlytics.recordException(capture(captured)) } returns Unit

        val root = IllegalArgumentException("secret-token-123 /projects/private")
        val outer = IllegalStateException("user-prompt-text host.internal", root)

        val result = CrashReporter(context).record(CrashSource.ChatOpen, outer)

        assertEquals(Result.Success(Unit), result)
        val sanitized = captured.captured
        assertEquals("chat_open (java.lang.IllegalStateException)", sanitized.message)
        assertFalse(sanitized.message.orEmpty().contains("user-prompt-text"))
        assertArrayEquals(outer.stackTrace, sanitized.stackTrace)
        val sanitizedCause = sanitized.cause
        assertNotNull(sanitizedCause)
        assertEquals("java.lang.IllegalArgumentException", sanitizedCause!!.message)
        assertFalse(sanitizedCause.message.orEmpty().contains("secret-token-123"))
        assertArrayEquals(root.stackTrace, sanitizedCause.stackTrace)
        assertNull(sanitizedCause.cause)
    }

    @Test
    fun recordStopsOnCyclicCausesAndMapsEverySource() {
        val crashlytics = initializedCrashlytics()
        val recorded = mutableListOf<Throwable>()
        every { crashlytics.recordException(capture(recorded)) } returns Unit

        val first = RuntimeException("first secret")
        val second = RuntimeException("second secret", first)
        first.initCause(second)

        val reporter = CrashReporter(context)
        val expected = listOf(
            CrashSource.SessionForegroundStart to "session_foreground_start",
            CrashSource.ScheduleServiceStart to "schedule_service_start",
            CrashSource.SessionServiceStart to "session_service_start",
            CrashSource.ScheduledTaskExecution to "scheduled_task_execution",
            CrashSource.ChatOpen to "chat_open",
            CrashSource.ProjectBackup to "project_backup",
        )
        for ((source, _) in expected) {
            assertEquals(Result.Success(Unit), reporter.record(source, first))
        }

        assertEquals(
            expected.map { (_, label) -> "$label (java.lang.RuntimeException)" },
            recorded.map { it.message },
        )
        assertEquals("java.lang.RuntimeException", recorded.first().cause?.message)
        assertNull(recorded.first().cause?.cause)
    }

    @Test
    fun recordSkipsCancellationExceptionAndUninitializedFirebase() {
        val crashlytics = initializedCrashlytics()
        val reporter = CrashReporter(context)

        assertEquals(Result.Success(Unit), reporter.record(CrashSource.ChatOpen, CancellationException("cancelled")))
        verify(exactly = 0) { crashlytics.recordException(any()) }

        every { FirebaseApp.getApps(context) } returns emptyList()
        assertEquals(Result.Success(Unit), reporter.record(CrashSource.ChatOpen, IllegalStateException("failure")))
        verify(exactly = 0) { FirebaseCrashlytics.getInstance() }
    }

    @Test
    fun recordReturnsFailureWhenFirebaseSdkThrows() {
        val crashlytics = initializedCrashlytics()
        every { crashlytics.recordException(any()) } throws IllegalStateException("sdk failure")

        val result = CrashReporter(context).record(CrashSource.ProjectBackup, IllegalStateException("boom"))

        assertTrue(result is Result.Failure)
    }
}
