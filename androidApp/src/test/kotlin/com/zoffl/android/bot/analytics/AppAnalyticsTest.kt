package com.zoffl.android.bot.analytics

import android.app.Application
import android.content.Context
import android.os.Bundle
import com.google.firebase.FirebaseApp
import com.google.firebase.analytics.FirebaseAnalytics
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun initializedFirebase(): FirebaseAnalytics {
        val firebase = mockk<FirebaseAnalytics>(relaxed = true)
        every { FirebaseApp.getApps(context) } returns listOf(mockk())
        every { FirebaseAnalytics.getInstance(context) } returns firebase
        return firebase
    }

    private fun bundleMap(bundle: Bundle?): Map<String, String?> =
        bundle?.keySet()?.associateWith(bundle::getString).orEmpty()

    @Test
    fun logForwardsEventsWithAndWithoutParams() {
        val firebase = initializedFirebase()
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        val analytics = AppAnalytics(context)
        analytics.log(CoreAppEvent.BackupFinished(true))
        analytics.log(CoreAppEvent.VoiceDictationCompleted)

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
    fun logOnceDeduplicatesAcrossRepeatedCallsAndInstances() {
        val firebase = initializedFirebase()
        val names = mutableListOf<String>()
        val bundles = mutableListOf<Bundle?>()
        every { firebase.logEvent(capture(names), captureNullable(bundles)) } returns Unit

        val first = AppAnalytics(context)
        first.logOnce(SetupAppEvent.SetupCompleted)
        first.logOnce(SetupAppEvent.SetupCompleted)
        AppAnalytics(context).logOnce(SetupAppEvent.SetupCompleted)

        assertEquals(listOf("setup_completed"), names)
        assertNull(bundles.single())
    }

    @Test
    fun skipsDispatchWhenFirebaseAppIsNotInitialized() {
        every { FirebaseApp.getApps(context) } returns emptyList()
        val analytics = AppAnalytics(context)

        analytics.log(CoreAppEvent.BotCreated)
        analytics.logOnce(SetupAppEvent.SetupCompleted)

        verify(exactly = 0) { FirebaseAnalytics.getInstance(any()) }

        val firebase = initializedFirebase()
        analytics.logOnce(SetupAppEvent.SetupCompleted)
        verify(exactly = 1) { firebase.logEvent("setup_completed", null) }
    }
}
