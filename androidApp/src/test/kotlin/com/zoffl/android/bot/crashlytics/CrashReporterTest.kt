package com.zoffl.android.bot.crashlytics

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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

    private fun initializedCrashlytics(target: Context = context): FirebaseCrashlytics {
        val crashlytics = mockk<FirebaseCrashlytics>(relaxed = true)
        every { FirebaseApp.getApps(target) } returns listOf(mockk())
        every { FirebaseCrashlytics.getInstance() } returns crashlytics
        return crashlytics
    }

    private fun telemetryStore(enabled: Boolean = true): TelemetrySettingsStore = mockk {
        coEvery { isEnabled() } returns Result.Success(enabled)
    }

    private fun TestScope.createReporter(
        target: Context = context,
        store: TelemetrySettingsStore = telemetryStore(),
    ): CrashReporter = CrashReporter(target, store, mockDispatchers(StandardTestDispatcher(testScheduler)))

    private fun contextWithMetadata(enabled: Boolean?): Context {
        val info = ApplicationInfo().apply {
            metaData = enabled?.let { flag -> Bundle().apply { putBoolean("firebase_crashlytics_collection_enabled", flag) } }
        }
        val packageManager = mockk<PackageManager> {
            every { getApplicationInfo("com.zoffl.android.bot", PackageManager.GET_META_DATA) } returns info
        }
        return mockk {
            every { packageName } returns "com.zoffl.android.bot"
            every { this@mockk.packageManager } returns packageManager
        }
    }

    @Test
    fun recordSanitizesStackTracesAndCauseChainWithoutRawMessages() = runTest {
        val crashlytics = initializedCrashlytics()
        val captured = slot<Throwable>()
        every { crashlytics.recordException(capture(captured)) } returns Unit

        val root = IllegalArgumentException("secret-token-123 /projects/private")
        val outer = IllegalStateException("user-prompt-text host.internal", root)

        val result = createReporter().record(CrashSource.ChatOpen, outer)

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
    fun recordStopsOnCyclicCausesAndMapsEverySource() = runTest {
        val crashlytics = initializedCrashlytics()
        val recorded = mutableListOf<Throwable>()
        every { crashlytics.recordException(capture(recorded)) } returns Unit

        val first = RuntimeException("first secret")
        val second = RuntimeException("second secret", first)
        first.initCause(second)

        val reporter = createReporter()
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
    fun recordSkipsCancellationExceptionAndUninitializedFirebase() = runTest {
        val crashlytics = initializedCrashlytics()
        val reporter = createReporter()

        assertEquals(Result.Success(Unit), reporter.record(CrashSource.ChatOpen, CancellationException("cancelled")))
        verify(exactly = 0) { crashlytics.recordException(any()) }

        every { FirebaseApp.getApps(context) } returns emptyList()
        assertEquals(Result.Success(Unit), reporter.record(CrashSource.ChatOpen, IllegalStateException("failure")))
        assertEquals(Result.Success(Unit), reporter.setCollectionEnabled(false))
        verify(exactly = 0) { FirebaseCrashlytics.getInstance() }
    }

    @Test
    fun recordReturnsFailureWhenFirebaseSdkThrows() = runTest {
        val crashlytics = initializedCrashlytics()
        every { crashlytics.recordException(any()) } throws IllegalStateException("sdk failure")

        val result = createReporter().record(CrashSource.ProjectBackup, IllegalStateException("boom"))

        assertTrue(result is Result.Failure)
    }

    @Test
    fun respectsPersistedStoreAndUpdatesCrashlyticsSdk() = runTest {
        val crashlytics = initializedCrashlytics()
        var enabled = false
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } answers { Result.Success(enabled) }
        }
        val reporter = createReporter(store = store)

        assertEquals(Result.Success(Unit), reporter.setCollectionEnabled(false))
        assertEquals(Result.Success(Unit), reporter.record(CrashSource.ChatOpen, IllegalStateException("ignored")))

        verify(exactly = 1) { crashlytics.setCrashlyticsCollectionEnabled(false) }
        verify(exactly = 1) { crashlytics.deleteUnsentReports() }
        verify(exactly = 0) { crashlytics.recordException(any()) }

        enabled = true
        assertEquals(Result.Success(Unit), reporter.setCollectionEnabled(true))
        assertEquals(Result.Success(Unit), reporter.record(CrashSource.ChatOpen, IllegalStateException("recorded")))
        verify(exactly = 1) { crashlytics.recordException(any()) }
    }

    @Test
    fun propagatesBuildMetadataStoreAndSdkFailures() = runTest {
        val releaseContext = contextWithMetadata(enabled = true)
        val releaseCrashlytics = initializedCrashlytics(releaseContext)
        assertEquals(Result.Success(Unit), createReporter(releaseContext).setCollectionEnabled(true))
        verify(exactly = 1) { releaseCrashlytics.setCrashlyticsCollectionEnabled(true) }
        verify(exactly = 0) { releaseCrashlytics.deleteUnsentReports() }

        val missingMetaContext = contextWithMetadata(enabled = null)
        val missingMetaCrashlytics = initializedCrashlytics(missingMetaContext)
        assertEquals(Result.Success(Unit), createReporter(missingMetaContext).setCollectionEnabled(true))
        verify(exactly = 1) { missingMetaCrashlytics.setCrashlyticsCollectionEnabled(false) }

        val failingPmContext = mockk<Context> {
            every { packageName } returns "com.zoffl.android.bot"
            every { packageManager } throws IllegalStateException("pm failed")
        }
        initializedCrashlytics(failingPmContext)
        assertTrue(createReporter(failingPmContext).setCollectionEnabled(true) is Result.Failure)

        val failingCrashlytics = initializedCrashlytics()
        every { failingCrashlytics.setCrashlyticsCollectionEnabled(any<Boolean>()) } throws IllegalStateException("sdk failed")
        assertTrue(createReporter().setCollectionEnabled(false) is Result.Failure)

        val failingStore = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } returns Result.Failure("store error")
        }
        assertEquals(
            Result.Failure("store error"),
            createReporter(store = failingStore).record(CrashSource.ChatOpen, IllegalStateException("boom")),
        )
    }
}
