package com.zoffl.mybot

import android.app.KeyguardManager
import android.hardware.display.DisplayManager
import android.view.Display
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ScheduledRun
import com.zoffl.mybot.schedule.RunTranscript
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ScheduledRunAcceptanceTest {
    @Test
    fun completedRunHasSavedHistoryWhilePhysicalDisplayRemainsLocked(): Unit = runBlocking {
        val taskId = InstrumentationRegistry.getArguments().getString("completedTaskId")
        assumeTrue(taskId != null)
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val tasks = JSONArray(File(app.filesDir, "scheduled-tasks.json").readText())
        val task = (0 until tasks.length()).map(tasks::getJSONObject).single { it.getString("id") == taskId }
        val run = task.getJSONObject("lastRun")
        assertEquals(run.toString(), "completed", run.getString("status"))
        val saved = ScheduledRun(run.getString("id"), task.optString("name"), task.getString("cwd"),
            run.getString("sessionId"), run.getString("startedAt"), run.getString("status"), "")
        val messages = RunTranscript(app).read(saved, limit = 500).messages
        assertTrue("Saved run has no user prompt", messages.any { it.role == ChatRole.User })
        assertTrue("Saved run has no assistant response", messages.any { it.role == ChatRole.Assistant && it.text.isNotBlank() })
        assertTrue("Saved run has no phone activity", messages.any { it.role == ChatRole.Tool && it.toolName == "phone" })
        assertEquals(Display.STATE_OFF, app.getSystemService(DisplayManager::class.java).getDisplay(0).state)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        assertTrue(keyguard.isDeviceLocked)
        assertTrue(keyguard.isKeyguardLocked)
    }
}
