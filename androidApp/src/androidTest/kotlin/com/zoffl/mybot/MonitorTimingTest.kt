package com.zoffl.mybot

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.RamReading
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Rule

class MonitorTimingTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @After
    fun closeSessionService() {
        compose.activityRule.scenario.close()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        context.stopService(Intent(context, SessionService::class.java))
        instrumentation.waitForIdleSync()
    }

    @Test
    fun measuresLiveRamSamples() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("monitorTiming") == "true")
        val monitor = ProcessMonitor()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Chat").performClick()
        withTimeout(120_000) {
            while (true) {
                val snapshot = monitor.load()
                if (snapshot.other is RamReading.Resident && snapshot.pi is RamReading.Resident) break
                delay(500)
            }
        }
        delay(2_000)
        repeat(5) { monitor.load() }
        repeat(5) { round ->
            val elapsed = ArrayList<Double>(100)
            val allocatedBefore = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
            repeat(100) {
                val start = SystemClock.elapsedRealtimeNanos()
                val snapshot = monitor.load()
                elapsed.add((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0)
                for (reading in listOf(snapshot.app, snapshot.other, snapshot.pi)) {
                    assertTrue("All three live processes must have resident memory readings.",
                        reading is RamReading.Resident && reading.kibibytes > 0)
                }
            }
            val allocatedBytes = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() - allocatedBefore
            val sorted = elapsed.sorted()
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("memoryTiming", "round=$round samples=${elapsed.size} errors=0 allocatedBytesPerSample=${allocatedBytes / 100.0} medianMs=${(sorted[49] + sorted[50]) / 2} minMs=${sorted.first()} maxMs=${sorted.last()}")
            })
        }
    }
}
