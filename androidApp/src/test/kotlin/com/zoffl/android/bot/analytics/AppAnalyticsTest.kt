package com.zoffl.android.bot.analytics

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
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
class AppAnalyticsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        mockkStatic(FirebaseApp::class)
        mockkStatic(FirebaseAnalytics::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(FirebaseApp::class, FirebaseAnalytics::class)
    }

    private fun initializedFirebase(target: Context = context): FirebaseAnalytics {
        val firebase = mockk<FirebaseAnalytics>(relaxed = true)
        every { FirebaseApp.getApps(target) } returns listOf(mockk())
        every { FirebaseAnalytics.getInstance(target) } returns firebase
        return firebase
    }

    private fun TestScope.telemetryStore(enabled: Boolean = true): TelemetrySettingsStore = mockk {
        coEvery { isEnabled() } returns Result.Success(enabled)
    }

    private fun TestScope.createAnalytics(
        target: Context = context,
        store: TelemetrySettingsStore = telemetryStore(),
    ): AppAnalytics = AppAnalytics(target, store, mockDispatchers(StandardTestDispatcher(testScheduler)))

    private fun contextWithMetadata(enabled: Boolean?): Context {
        val info = ApplicationInfo().apply {
            metaData = enabled?.let { flag -> Bundle().apply { putBoolean("firebase_analytics_collection_enabled", flag) } }
        }
        val packageManager = mockk<PackageManager> {
            every { getApplicationInfo("com.zoffl.android.bot", PackageManager.GET_META_DATA) } returns info
        }
        return mockk {
            every { packageName } returns "com.zoffl.android.bot"
            every { this@mockk.packageManager } returns packageManager
        }
    }

    private fun bundleMap(bundle: Bundle?): Map<String, String?> =
        bundle?.keySet()?.associateWith(bundle::getString).orEmpty()

    @Test
    fun logForwardsEventsWithAndWithoutParams() = runTest {
        val firebase = initializedFirebase()
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        val analytics = createAnalytics()
        assertEquals(Result.Success(Unit), analytics.log(CoreAppEvent.BackupFinished(true)))
        assertEquals(Result.Success(Unit), analytics.log(CoreAppEvent.VoiceDictationCompleted))

        assertEquals(
            listOf(
                "backup_finished" to mapOf("succeeded" to "true"),
                "voice_dictation_completed" to emptyMap(),
            ),
            names.zip(bundles.map(::bundleMap)),
        )
        assertNull(bundles[1])
    }

    @Test
    fun logOnceDeduplicatesAcrossRepeatedCallsAndInstances() = runTest {
        val firebase = initializedFirebase()
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        val first = createAnalytics()
        assertEquals(Result.Success(Unit), first.logOnce(SetupAppEvent.SetupCompleted))
        assertEquals(Result.Success(Unit), first.logOnce(SetupAppEvent.SetupCompleted))
        assertEquals(Result.Success(Unit), createAnalytics().logOnce(SetupAppEvent.SetupCompleted))

        assertEquals(listOf("setup_completed"), names)
        assertNull(bundles.single())
    }

    @Test
    fun skipsDispatchWhenFirebaseAppIsNotInitialized() = runTest {
        every { FirebaseApp.getApps(context) } returns emptyList()
        val analytics = createAnalytics()

        assertEquals(Result.Success(Unit), analytics.log(CoreAppEvent.BotCreated))
        assertEquals(Result.Success(Unit), analytics.logOnce(SetupAppEvent.SetupCompleted))
        assertEquals(Result.Success(Unit), analytics.setCollectionEnabled(false))

        verify(exactly = 0) { FirebaseAnalytics.getInstance(any()) }

        val firebase = initializedFirebase()
        assertEquals(Result.Success(Unit), analytics.setCollectionEnabled(true))
        assertEquals(Result.Success(Unit), analytics.logOnce(SetupAppEvent.SetupCompleted))
        verify(exactly = 1) { firebase.logEvent("setup_completed", null) }
    }

    @Test
    fun respectsPersistedStoreAndUpdatesFirebaseSdk() = runTest {
        val firebase = initializedFirebase()
        var enabled = false
        val store = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } answers { Result.Success(enabled) }
        }
        val analytics = createAnalytics(store = store)

        assertEquals(Result.Success(Unit), analytics.setCollectionEnabled(false))
        assertEquals(Result.Success(Unit), analytics.log(CoreAppEvent.BotCreated))
        assertEquals(Result.Success(Unit), analytics.logOnce(SetupAppEvent.SetupCompleted))

        verify(exactly = 1) { firebase.setAnalyticsCollectionEnabled(false) }
        verify(exactly = 1) { firebase.resetAnalyticsData() }
        verify(exactly = 0) { firebase.logEvent(any(), any()) }

        enabled = true
        assertEquals(Result.Success(Unit), analytics.setCollectionEnabled(true))
        assertEquals(Result.Success(Unit), analytics.logOnce(SetupAppEvent.SetupCompleted))
        verify(exactly = 1) { firebase.logEvent("setup_completed", null) }
    }

    @Test
    fun propagatesStoreMetadataClaimAndSdkFailures() = runTest {
        val releaseContext = contextWithMetadata(enabled = true)
        val releaseFirebase = initializedFirebase(releaseContext)
        assertEquals(Result.Success(Unit), createAnalytics(releaseContext).setCollectionEnabled(true))
        verify(exactly = 1) { releaseFirebase.setAnalyticsCollectionEnabled(true) }
        verify(exactly = 0) { releaseFirebase.resetAnalyticsData() }

        val missingMetaContext = contextWithMetadata(enabled = null)
        val missingMetaFirebase = initializedFirebase(missingMetaContext)
        assertEquals(Result.Success(Unit), createAnalytics(missingMetaContext).setCollectionEnabled(true))
        verify(exactly = 1) { missingMetaFirebase.setAnalyticsCollectionEnabled(false) }

        val failingPmContext = mockk<Context> {
            every { packageName } returns "com.zoffl.android.bot"
            every { packageManager } throws IllegalStateException("pm failed")
        }
        initializedFirebase(failingPmContext)
        assertTrue(createAnalytics(failingPmContext).setCollectionEnabled(true) is Result.Failure)

        val failingFirebase = initializedFirebase()
        every { failingFirebase.setAnalyticsCollectionEnabled(any()) } throws IllegalStateException("sdk failed")
        assertTrue(createAnalytics().setCollectionEnabled(false) is Result.Failure)

        every { failingFirebase.logEvent(any(), any()) } throws IllegalStateException("log failed")
        assertTrue(createAnalytics().log(CoreAppEvent.BotCreated) is Result.Failure)

        val failingStore = mockk<TelemetrySettingsStore> {
            coEvery { isEnabled() } returns Result.Failure("read failed")
        }
        assertEquals(Result.Failure("read failed"), createAnalytics(store = failingStore).log(CoreAppEvent.BotCreated))

        val editor = mockk<SharedPreferences.Editor>(relaxed = true) {
            every { putBoolean(any(), true) } returns this
            every { commit() } returns false
        }
        val prefs = mockk<SharedPreferences> {
            every { getBoolean(any(), false) } returns false
            every { edit() } returns editor
        }
        val failingClaimContext = mockk<Context> {
            every { getSharedPreferences("app_analytics", Context.MODE_PRIVATE) } returns prefs
        }
        initializedFirebase(failingClaimContext)
        assertTrue(createAnalytics(failingClaimContext).logOnce(SetupAppEvent.SetupCompleted) is Result.Failure)
    }
}
