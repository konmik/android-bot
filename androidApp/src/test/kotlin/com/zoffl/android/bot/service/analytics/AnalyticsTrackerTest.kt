package com.zoffl.android.bot.service.analytics

import android.app.Application
import com.zoffl.android.bot.fixtures.mockAnalytics
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.mockSetupAnalyticsStore
import com.zoffl.android.bot.gateway.analytics.SetupAnalyticsStore
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.readiness.SetupPartial
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AnalyticsTrackerTest {
    private fun setupReadyStatus(): SetupReady {
        val model = AvailableModel("p1", "m1", "Model 1")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("p1", "Provider 1", true, emptyList(), null)),
            models = listOf(model),
            defaultModel = modelRefOf(model),
        )
        return SetupReady(
            provider = ProviderSessionState(catalog, model),
            device = DeviceControlState(),
            credential = ScreenCredentialState(CredentialKind.None),
            search = SearchPreferences(SearchSettings(listOf(SearchEngine("e1", "Engine", false, false))), "e1"),
        )
    }

    private fun setupPartialStatus(): SetupPartial = SetupPartial(
        provider = Readiness.NotSetUp,
        device = Readiness.NotSetUp,
        credential = Readiness.NotSetUp,
        search = Readiness.NotSetUp,
        permissions = AppPermissionState(emptyList()),
    )

    @Test
    fun dispatchesAllTrackingMethodsAndIsolatesFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val analytics = mockAnalytics(Result.Failure("Firebase unavailable"))
        val tracker = AnalyticsTracker(analytics, mockSetupAnalyticsStore(), mockDispatchers(dispatcher))
        val schedule = TaskSchedule.At("2026-01-01T00:05:00Z")
        val action = TaskAction.Pi("Run")

        tracker.trackScheduledTaskCreated(schedule, action)
        tracker.trackScheduledTaskFinished(action, "completed")
        tracker.trackScheduledTaskCancelled()
        tracker.trackScheduledTaskDeleted()
        tracker.trackBotCreated()
        tracker.trackBotDeleted()
        tracker.trackChatMessageSent(true, false)
        tracker.trackProviderAuthCompleted("oauth")
        tracker.trackDefaultModelSelected()
        tracker.trackDeviceControlConnected()
        tracker.trackWebSearchConfigured("braveapi")
        tracker.trackScreenCredentialSaved(CredentialKind.Pin)
        tracker.trackBackupFinished(true)
        tracker.trackVoiceDictationCompleted()
        runCurrent()

        coVerify(exactly = 1) { analytics.logScheduledTaskCreated(schedule, action) }
        coVerify(exactly = 1) { analytics.logScheduledTaskFinished(action, "completed") }
        coVerify(exactly = 1) { analytics.logScheduledTaskCancelled() }
        coVerify(exactly = 1) { analytics.logScheduledTaskDeleted() }
        coVerify(exactly = 1) { analytics.logBotCreated() }
        coVerify(exactly = 1) { analytics.logBotDeleted() }
        coVerify(exactly = 1) { analytics.logChatMessageSent(true, false) }
        coVerify(exactly = 1) { analytics.logProviderAuthCompleted("oauth") }
        coVerify(exactly = 1) { analytics.logDefaultModelSelected() }
        coVerify(exactly = 1) { analytics.logDeviceControlConnected() }
        coVerify(exactly = 1) { analytics.logWebSearchConfigured("braveapi") }
        coVerify(exactly = 1) { analytics.logScreenCredentialSaved(CredentialKind.Pin) }
        coVerify(exactly = 1) { analytics.logBackupFinished(true) }
        coVerify(exactly = 1) { analytics.logVoiceDictationCompleted() }
    }

    @Test
    fun setupCompletionSkipsNonReadyAndHandlesStoreAndAnalyticsOutcomes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ready = setupReadyStatus()

        val partialAnalytics = mockAnalytics()
        val partialStore = mockSetupAnalyticsStore(logged = false)
        AnalyticsTracker(partialAnalytics, partialStore, mockDispatchers(dispatcher))
            .trackSetupCompletedIfReady(setupPartialStatus())
        runCurrent()
        coVerify(exactly = 0) { partialStore.isSetupCompletedLogged() }
        coVerify(exactly = 0) { partialAnalytics.logSetupCompleted() }

        val readFailAnalytics = mockAnalytics()
        val readFailStore = mockk<SetupAnalyticsStore> {
            coEvery { isSetupCompletedLogged() } returns Result.Failure("Read failed")
            coEvery { markSetupCompletedLogged() } returns Result.Success(Unit)
        }
        AnalyticsTracker(readFailAnalytics, readFailStore, mockDispatchers(dispatcher))
            .trackSetupCompletedIfReady(ready)
        runCurrent()
        coVerify(exactly = 0) { readFailAnalytics.logSetupCompleted() }
        coVerify(exactly = 0) { readFailStore.markSetupCompletedLogged() }

        val alreadyLoggedAnalytics = mockAnalytics()
        val alreadyLoggedStore = mockSetupAnalyticsStore(logged = true)
        AnalyticsTracker(alreadyLoggedAnalytics, alreadyLoggedStore, mockDispatchers(dispatcher))
            .trackSetupCompletedIfReady(ready)
        runCurrent()
        coVerify(exactly = 0) { alreadyLoggedAnalytics.logSetupCompleted() }
        coVerify(exactly = 0) { alreadyLoggedStore.markSetupCompletedLogged() }

        val logFailAnalytics = mockAnalytics(Result.Failure("Log failed"))
        val logFailStore = mockSetupAnalyticsStore(logged = false)
        AnalyticsTracker(logFailAnalytics, logFailStore, mockDispatchers(dispatcher))
            .trackSetupCompletedIfReady(ready)
        runCurrent()
        coVerify(exactly = 1) { logFailAnalytics.logSetupCompleted() }
        coVerify(exactly = 0) { logFailStore.markSetupCompletedLogged() }

        val persistFailAnalytics = mockAnalytics()
        val persistFailStore = mockk<SetupAnalyticsStore> {
            coEvery { isSetupCompletedLogged() } returns Result.Success(false)
            coEvery { markSetupCompletedLogged() } returns Result.Failure("Persist failed")
        }
        val persistFailTracker = AnalyticsTracker(persistFailAnalytics, persistFailStore, mockDispatchers(dispatcher))
        persistFailTracker.trackSetupCompletedIfReady(ready)
        persistFailTracker.trackBotCreated()
        runCurrent()
        coVerify(exactly = 1) { persistFailAnalytics.logSetupCompleted() }
        coVerify(exactly = 1) { persistFailStore.markSetupCompletedLogged() }
        coVerify(exactly = 1) { persistFailAnalytics.logBotCreated() }
    }

    @Test
    fun concurrentSetupReadyCallsOnlyLogOnceUnderMutex() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ready = setupReadyStatus()
        var logged = false
        val gate = CompletableDeferred<Unit>()
        val analytics = mockAnalytics()
        coEvery { analytics.logSetupCompleted() } coAnswers {
            gate.await()
            Result.Success(Unit)
        }
        val store = mockk<SetupAnalyticsStore> {
            coEvery { isSetupCompletedLogged() } answers { Result.Success(logged) }
            coEvery { markSetupCompletedLogged() } answers {
                logged = true
                Result.Success(Unit)
            }
        }
        val tracker = AnalyticsTracker(analytics, store, mockDispatchers(dispatcher))

        tracker.trackSetupCompletedIfReady(ready)
        tracker.trackSetupCompletedIfReady(ready)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        coVerify(exactly = 1) { analytics.logSetupCompleted() }
        coVerify(exactly = 1) { store.markSetupCompletedLogged() }
    }
}
