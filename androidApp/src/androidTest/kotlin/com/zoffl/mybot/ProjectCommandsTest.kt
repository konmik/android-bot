package com.zoffl.mybot

import com.zoffl.mybot.result.assertSuccess

import org.koin.mp.KoinPlatform

import android.app.Application
import android.app.AlarmManager
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.schedule.ScheduleTasks
import java.util.UUID
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.Assume.assumeTrue

class ProjectCommandsTest {
    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    @Test
    fun deletesSchedulesInBotAndChildFoldersOnly() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        assumeTrue(app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
        val schedules = KoinPlatform.getKoin().get<ScheduleTasks>()
        val cwd = "/projects/schedule-bot-${UUID.randomUUID()}"
        val ids = mutableListOf<String>()
        try {
            for (directory in listOf(cwd, "$cwd/child", "$cwd-other")) {
                val task = schedules.command(UUID.randomUUID().toString(), buildJsonObject {
                    put("operation", "add"); put("cwd", directory); put("at", Instant.now().plusSeconds(3600).toString())
                    put("action", buildJsonObject { put("type", "pi"); put("prompt", "Do your thing.") })
                }).assertSuccess().getValue("task").jsonObject
                ids += task.getValue("id").jsonPrimitive.content
            }
            schedules.deleteForDirectory(cwd).assertSuccess()
            val remaining = schedules.command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "list") }).assertSuccess()
                .getValue("tasks").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
            assertFalse(ids[0] in remaining)
            assertFalse(ids[1] in remaining)
            assertTrue(ids[2] in remaining)
        } finally {
            ids.forEach { schedules.command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "delete"); put("id", it) }).assertSuccess() }
        }
    }
}
