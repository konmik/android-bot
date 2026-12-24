package com.zoffl.android.bot

import com.zoffl.android.bot.result.assertSuccess

import org.koin.mp.KoinPlatform

import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import java.util.UUID
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule

class ProjectCommandsTest {
    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    @Test
    fun deletesSchedulesInBotAndChildFoldersOnly() = runBlocking {
        val schedules = KoinPlatform.getKoin().get<ScheduleTasks>()
        val cwd = "/projects/schedule-bot-${UUID.randomUUID()}"
        val ids = mutableListOf<String>()
        try {
            val due = Instant.now().plusSeconds(3600)
            for (directory in listOf(cwd, "$cwd/child", "$cwd-other")) {
                val task = schedules.add(
                    requestId = UUID.randomUUID().toString(),
                    name = null,
                    schedule = TaskSchedule.At(due.toString()),
                    action = TaskAction.Pi("Do your thing."),
                    cwd = directory,
                    timeoutSeconds = 300,
                    nextRunAt = due,
                ).assertSuccess().task
                ids += task.id
            }
            schedules.deleteForDirectory(cwd).assertSuccess()
            val remaining = schedules.tasks().assertSuccess().map { it.id }
            assertFalse(ids[0] in remaining)
            assertFalse(ids[1] in remaining)
            assertTrue(ids[2] in remaining)
        } finally {
            ids.forEach { schedules.delete(it).assertSuccess() }
        }
    }
}
