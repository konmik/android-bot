package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.RamReading
import com.zoffl.mybot.ui.App
import androidx.test.espresso.Espresso.pressBack
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MonitorTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun drawerShowsRamAtBottomAndRefreshesOnlyWhileOpen() {
        val calls = AtomicInteger()
        compose.setContent {
            App(ChatState(), {}, deviceControlConnected = true, providerCatalog = authenticatedModelCatalog(), backHandler = { enabled, onBack -> BackHandler(enabled, onBack) }, loadMonitor = {
                MonitorSnapshot(RamReading.Resident(calls.incrementAndGet() * 1024L), RamReading.Stopped, RamReading.Unavailable)
            })
        }
        compose.runOnIdle { assertEquals(0, calls.get()) }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Monitor").assertDoesNotExist()
        compose.onNodeWithText("RAM").assertIsDisplayed()
        val ram = compose.onNodeWithText("RAM").fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(ram.top > root.center.y)
        val settings = compose.onNodeWithText("Settings").fetchSemanticsNode().boundsInRoot
        assertTrue(settings.bottom < ram.top)
        compose.onNodeWithText("App").assertIsDisplayed()
        compose.onNodeWithText("Other").assertIsDisplayed()
        compose.onNodeWithText("Pi").assertIsDisplayed()
        compose.onNodeWithText("1.0 MiB").assertIsDisplayed()
        compose.onNodeWithText("Stopped").assertIsDisplayed()
        compose.onNodeWithText("Unavailable").assertIsDisplayed()
        compose.waitUntil(5_000) { calls.get() >= 2 }
        compose.onNodeWithText("2.0 MiB").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        val finished = calls.get()
        compose.mainClock.advanceTimeBy(3_000)
        compose.runOnIdle { assertEquals(finished, calls.get()) }
    }

    @Test
    fun closingDrawerCancelsPendingReading() {
        val started = AtomicBoolean()
        val cancelled = AtomicBoolean()
        compose.setContent {
            App(ChatState(), {}, deviceControlConnected = true, providerCatalog = authenticatedModelCatalog(), backHandler = { enabled, onBack -> BackHandler(enabled, onBack) }, loadMonitor = {
                started.set(true)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.set(true)
                }
            })
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.waitForIdle()
        compose.waitUntil { started.get() }
        pressBack()
        compose.waitUntil { cancelled.get() }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
    }

    @Test
    fun pausingCancelsReadingAndResumingStartsFreshReading() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        val calls = AtomicInteger()
        val cancellations = AtomicInteger()
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                App(ChatState(), {}, deviceControlConnected = true, providerCatalog = authenticatedModelCatalog(), backHandler = { enabled, onBack -> BackHandler(enabled, onBack) }, loadMonitor = {
                    calls.incrementAndGet()
                    try {
                        awaitCancellation()
                    } finally {
                        cancellations.incrementAndGet()
                    }
                })
            }
        }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.waitForIdle()
        compose.waitUntil { calls.get() == 1 }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        compose.waitUntil { cancellations.get() == 1 }
        compose.mainClock.advanceTimeBy(3_000)
        compose.runOnIdle { assertEquals(1, calls.get()) }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.waitUntil { calls.get() == 2 }
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.DESTROYED }
        compose.waitUntil { cancellations.get() == 2 }
    }
}
