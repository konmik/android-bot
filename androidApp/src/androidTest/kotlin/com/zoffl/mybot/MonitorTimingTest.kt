package com.zoffl.mybot

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.monitor.RamReading
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Rule

class MonitorTimingTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun measuresLiveRamSamples() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("monitorTiming") == "true")
        val monitor = ProcessMonitor()
        compose.onNodeWithText("Open chat").performClick()
        withTimeout(120_000) {
            while (true) {
                val snapshot = monitor.load()
                if (snapshot.proot is RamReading.Resident && snapshot.pi is RamReading.Resident) break
                delay(500)
            }
        }
        delay(2_000)
        repeat(5) { monitor.load() }
        val elapsed = mutableListOf<Double>()
        repeat(30) {
            val start = SystemClock.elapsedRealtimeNanos()
            val snapshot = monitor.load()
            elapsed.add((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0)
            for (reading in listOf(snapshot.app, snapshot.proot, snapshot.pi)) {
                assertTrue("All three live processes must have resident memory readings.",
                    reading is RamReading.Resident && reading.kibibytes > 0)
            }
        }
        val sorted = elapsed.sorted()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
            putString("memoryTiming", "samples=${elapsed.size} errors=0 medianMs=${(sorted[14] + sorted[15]) / 2} minMs=${sorted.first()} maxMs=${sorted.last()} samplesMs=${elapsed.joinToString(",")}")
        })
    }
}
