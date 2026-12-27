package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.stateful.search.SearchPreferences

import com.zoffl.android.bot.util.Result

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.RamReading
import com.zoffl.android.bot.gateway.monitor.DiskSnapshot
import com.zoffl.android.bot.gateway.monitor.DiskReading
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.TestApp as App
import androidx.test.espresso.Espresso.pressBack
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.flow.MutableSharedFlow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class MonitorTest {
    private val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun appInformationShowsVersionAndGroupedUsageAndRefreshesRamOnlyWhileOpen() {
        val calls = AtomicInteger()
        val diskCalls = AtomicInteger()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.NotStarted(), appVersion = "2.3.4", device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadDiskUsage = {
                diskCalls.incrementAndGet()
                DiskSnapshot(bots = DiskReading.Used(10L * 1024 * 1024), pi = DiskReading.Used(20L * 1024 * 1024),
                    sandbox = DiskReading.Used(40L * 1024 * 1024), other = DiskReading.Used(30L * 1024 * 1024))
            },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                awaitMonitorTick = { ticks.first() },
                loadMonitor = {
                MonitorSnapshot(app = RamReading.Resident(calls.incrementAndGet() * 1024L), pi = RamReading.Stopped, other = RamReading.Unavailable)
            },
            )
        }
        compose.runOnIdle { assertEquals(0, calls.get()) }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Version").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, calls.get()); assertEquals(0, diskCalls.get()) }
        compose.onNodeWithText("App information").performScrollTo().performClick()
        compose.onNodeWithText("App information").assertIsDisplayed()
        compose.onNodeWithText("Providers and models").assertDoesNotExist()
        compose.onNodeWithText("Version").assertIsDisplayed()
        compose.onNodeWithText("2.3.4").assertIsDisplayed()
        compose.onNode(hasText("App") and isHeading(), useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasText("RAM") and isHeading(), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("1.0 MiB").assertIsDisplayed()
        compose.onNodeWithText("Stopped").assertIsDisplayed()
        compose.onNodeWithText("Unavailable").assertIsDisplayed()
        ticks.tryEmit(Unit)
        compose.runOnIdle { assertEquals(2, calls.get()) }
        compose.onNodeWithText("2.0 MiB").assertIsDisplayed()
        compose.onNode(hasText("Disk usage") and isHeading(), useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Bots").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("10.0 MiB").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("20.0 MiB").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Sandbox").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("40.0 MiB").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("30.0 MiB").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, diskCalls.get()) }
        pressBack()
        compose.onNodeWithText("App information").assertIsDisplayed()
        compose.onNodeWithText("Version").assertDoesNotExist()
        val finished = calls.get()
        ticks.tryEmit(Unit)
        compose.runOnIdle { assertEquals(finished, calls.get()) }
    }

    @Test
    fun pendingDiskScanDoesNotDelayRamReadings() {
        val calls = AtomicInteger()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.NotStarted())),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                awaitMonitorTick = { ticks.first() },
                loadDiskUsage = { awaitCancellation() },
                loadMonitor = { MonitorSnapshot(app = RamReading.Resident(calls.incrementAndGet() * 1024L)) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("App information").performScrollTo().performClick()
        compose.onNodeWithText("1.0 MiB").assertIsDisplayed()
        compose.onNodeWithText("Version").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithTag("content-reload-progress").assertExists()
        compose.onNode(hasText("Disk usage") and isHeading(), useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Scanning").assertIsDisplayed()
        ticks.tryEmit(Unit)
        compose.runOnIdle { assertEquals(2, calls.get()) }
        compose.onNodeWithText("2.0 MiB").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun leavingAppInformationCancelsPendingReadings() {
        val started = AtomicBoolean()
        val cancelled = AtomicBoolean()
        val diskStarted = AtomicBoolean()
        val diskCancelled = AtomicBoolean()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.NotStarted(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadDiskUsage = {
                diskStarted.set(true)
                try { awaitCancellation() } finally { diskCancelled.set(true) }
            },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                awaitMonitorTick = { ticks.first() },
                loadMonitor = {
                started.set(true)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.set(true)
                }
            },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("App information").performScrollTo().performClick()
        compose.waitForIdle()
        compose.waitUntil { started.get() && diskStarted.get() }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("App information").assertIsDisplayed()
        compose.onNodeWithText("Version").assertDoesNotExist()
        compose.waitUntil { cancelled.get() && diskCancelled.get() }
    }

    @Test
    fun pausingStopsRamPollingAndKeepsTheOriginalDiskLoad() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val calls = AtomicInteger()
        val cancellations = AtomicInteger()
        val diskCalls = AtomicInteger()
        val diskCancellations = AtomicInteger()
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                App(
                    components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.NotStarted(), device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()))),
                    onSend = {},
                    loadDiskUsage = {
                    diskCalls.incrementAndGet()
                    try { awaitCancellation() } finally { diskCancellations.incrementAndGet() }
                },
                    loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                awaitMonitorTick = { ticks.first() },
                    loadMonitor = {
                    calls.incrementAndGet()
                    try {
                        awaitCancellation()
                    } finally {
                        cancellations.incrementAndGet()
                    }
                },
                )
            }
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("App information").performScrollTo().performClick()
        compose.waitForIdle()
        compose.waitUntil { calls.get() == 1 && diskCalls.get() == 1 }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        compose.waitUntil { cancellations.get() == 1 }
        ticks.tryEmit(Unit)
        compose.runOnIdle { assertEquals(1, calls.get()); assertEquals(1, diskCalls.get()); assertEquals(0, diskCancellations.get()) }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitUntil { calls.get() == 2 }
        compose.runOnIdle { assertEquals(1, diskCalls.get()); assertEquals(0, diskCancellations.get()) }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        compose.waitUntil { cancellations.get() == 2 }
        compose.runOnIdle { assertEquals(0, diskCancellations.get()) }
    }
}
