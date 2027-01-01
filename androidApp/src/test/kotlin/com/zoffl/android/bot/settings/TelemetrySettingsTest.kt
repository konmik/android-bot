package com.zoffl.android.bot.settings

import android.app.Application
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.stateful.settings.TelemetrySettingsState
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class TelemetrySettingsTest {
    private fun mockAnalytics(): AppAnalytics = mockk {
        coEvery { setCollectionEnabled(any()) } returns Result.Success(Unit)
    }

    private fun mockCrashReporter(): CrashReporter = mockk {
        coEvery { setCollectionEnabled(any()) } returns Result.Success(Unit)
    }

    @Test
    fun ensureLoadedReadsSavedPreferenceAndSyncsToggles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var persisted = false
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } answers { Result.Success(persisted) }
            coEvery { setEnabled(any()) } answers {
                persisted = firstArg()
                Result.Success(Unit)
            }
        }
        val analytics = mockAnalytics()
        val crashReporter = mockCrashReporter()

        val settings = TelemetrySettings(store, analytics, crashReporter, mockDispatchers(dispatcher))
        settings.load().assertSuccess()

        assertEquals(TelemetrySettingsState.Loaded(enabled = false), settings.state.value)
        coVerify(exactly = 1) { analytics.setCollectionEnabled(false) }
        coVerify(exactly = 1) { crashReporter.setCollectionEnabled(false) }

        settings.setEnabled(true).assertSuccess()
        assertEquals(TelemetrySettingsState.Loaded(enabled = true), settings.state.value)
        coVerify(exactly = 1) { analytics.setCollectionEnabled(true) }
        coVerify(exactly = 1) { crashReporter.setCollectionEnabled(true) }
        coVerify(exactly = 1) { store.setEnabled(true) }
    }

    @Test
    fun rejectsUnloadedAndConcurrentSavesAndPublishesSaveError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val saveGate = CompletableDeferred<Result<Unit, String>>()
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } returns Result.Success(true)
            coEvery { setEnabled(false) } coAnswers { saveGate.await() }
        }
        val analytics = mockAnalytics()
        val crashReporter = mockCrashReporter()

        val settings = TelemetrySettings(store, analytics, crashReporter, mockDispatchers(dispatcher))
        assertEquals("Analytics and crash reporting settings are still loading.", settings.setEnabled(false).assertFailure())

        settings.load().assertSuccess()
        assertEquals(TelemetrySettingsState.Loaded(enabled = true), settings.state.value)

        var firstResult: Result<Unit, String>? = null
        val firstSave = launch { firstResult = settings.setEnabled(false) }
        runCurrent()
        assertEquals(TelemetrySettingsState.Loaded(enabled = true, saving = true), settings.state.value)
        assertEquals("Analytics and crash reporting settings are already saving.", settings.setEnabled(false).assertFailure())

        saveGate.complete(Result.Failure("Disk full"))
        firstSave.join()
        assertEquals("Disk full", firstResult?.assertFailure())
        assertEquals(TelemetrySettingsState.Loaded(enabled = true, saving = false, error = "Disk full"), settings.state.value)
        coVerify(exactly = 0) { analytics.setCollectionEnabled(false) }
        coVerify(exactly = 0) { crashReporter.setCollectionEnabled(false) }
    }

    @Test
    fun modelsLoadFailuresSdkFailuresAndTimeoutsWithoutCancellingCaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var loadMode = "fail"
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } coAnswers {
                when (loadMode) {
                    "fail" -> Result.Failure("Read failed")
                    "hang" -> awaitCancellation()
                    else -> Result.Success(true)
                }
            }
            coEvery { setEnabled(false) } coAnswers { awaitCancellation() }
        }
        var analyticsOutcome: Result<Unit, String> = Result.Failure("analytics sdk error")
        val analytics = mockk<AppAnalytics> {
            coEvery { setCollectionEnabled(any()) } answers { analyticsOutcome }
        }
        val crashReporter = mockCrashReporter()

        val settings = TelemetrySettings(store, analytics, crashReporter, mockDispatchers(dispatcher))
        assertEquals("Read failed", settings.load().assertFailure())
        assertEquals(TelemetrySettingsState.Failed("Read failed"), settings.state.value)

        loadMode = "hang"
        assertEquals("Could not load analytics and crash reporting settings.", settings.load().assertFailure())
        assertTrue(isActive)
        assertEquals(
            TelemetrySettingsState.Failed("Could not load analytics and crash reporting settings."),
            settings.state.value,
        )

        loadMode = "ok"
        assertEquals("analytics sdk error", settings.load().assertFailure())
        assertEquals(TelemetrySettingsState.Failed("analytics sdk error"), settings.state.value)

        analyticsOutcome = Result.Success(Unit)
        settings.load().assertSuccess()
        assertEquals(TelemetrySettingsState.Loaded(enabled = true), settings.state.value)

        assertEquals("Could not save analytics and crash reporting settings.", settings.setEnabled(false).assertFailure())
        assertTrue(isActive)
        assertEquals(
            TelemetrySettingsState.Loaded(
                enabled = true,
                saving = false,
                error = "Could not save analytics and crash reporting settings.",
            ),
            settings.state.value,
        )
    }

    @Test
    fun acceptedSaveSurvivesCallerCancellationAndPropagatesSdkFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val writeGate = CompletableDeferred<Result<Unit, String>>()
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } returns Result.Success(true)
            coEvery { setEnabled(false) } coAnswers { writeGate.await() }
        }
        val analytics = mockAnalytics()
        val crashReporter = mockk<CrashReporter> {
            coEvery { setCollectionEnabled(true) } returns Result.Success(Unit)
            coEvery { setCollectionEnabled(false) } returns Result.Failure("crashlytics sync failed")
        }

        val settings = TelemetrySettings(store, analytics, crashReporter, mockDispatchers(dispatcher))
        settings.load().assertSuccess()

        val caller = launch { settings.setEnabled(false) }
        runCurrent()
        assertEquals(TelemetrySettingsState.Loaded(enabled = true, saving = true), settings.state.value)

        caller.cancel()
        runCurrent()
        writeGate.complete(Result.Success(Unit))
        runCurrent()

        assertEquals(
            TelemetrySettingsState.Loaded(enabled = false, saving = false, error = "crashlytics sync failed"),
            settings.state.value,
        )
        coVerify(exactly = 1) { analytics.setCollectionEnabled(false) }
        coVerify(exactly = 1) { crashReporter.setCollectionEnabled(false) }
    }

    @Test
    fun serializedOperationsPreventStaleLoadFromOverwritingToggle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var persisted = true
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } answers { Result.Success(persisted) }
            coEvery { setEnabled(any()) } answers {
                persisted = firstArg()
                Result.Success(Unit)
            }
        }
        val analytics = mockAnalytics()
        val crashReporter = mockCrashReporter()

        val settings = TelemetrySettings(store, analytics, crashReporter, mockDispatchers(dispatcher))
        settings.load().assertSuccess()

        val saveJob = launch { settings.setEnabled(false).assertSuccess() }
        val reloadJob = launch { settings.load().assertSuccess() }
        saveJob.join()
        reloadJob.join()

        assertEquals(TelemetrySettingsState.Loaded(enabled = false), settings.state.value)
        coVerify(exactly = 2) { analytics.setCollectionEnabled(false) }
        coVerify(exactly = 2) { crashReporter.setCollectionEnabled(false) }
    }
}
