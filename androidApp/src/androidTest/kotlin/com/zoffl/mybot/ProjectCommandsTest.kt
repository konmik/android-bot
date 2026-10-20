package com.zoffl.mybot

import android.app.Application
import android.app.AlarmManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.schedule.ScheduleTasks
import java.io.File
import java.util.UUID
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.Assume.assumeTrue
import org.json.JSONObject

class ProjectCommandsTest {
    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    @Test
    fun createsWithoutOpeningAndDeletesFromTheLiveProjectList() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val sessions = ProjectSessions(app)
        val selected = sessions.projects.value.selectedId
        val folder = "bot-command-${UUID.randomUUID()}"
        var id: String? = null
        try {
            DeviceControl.start(app)
            DeviceControl.bindProjects(sessions)
            val created = sessions.command(buildJsonObject {
                put("operation", "create"); put("name", "Test bot"); put("folder", folder)
            }).getValue("project").jsonObject
            id = created.getValue("id").jsonPrimitive.content
            assertEquals("/projects/$folder", created.getValue("cwd").jsonPrimitive.content)
            assertEquals(selected, sessions.projects.value.selectedId)
            assertEquals(null, sessions.projects.value.projects.first { it.id == id }.sessionId)
            val directory = File(app.filesDir, "linux/data/projects/$folder")
            File(directory, "AGENTS.md").writeText("Follow the bot instructions.")
            File(directory, "MEMORY.md").writeText("Bot notes.")
            val listed = sessions.command(buildJsonObject { put("operation", "list") })
            assertTrue(listed.getValue("projects").jsonArray.any { it.jsonObject["id"]?.jsonPrimitive?.content == id })
            sessions.select(id)
            assertEquals(id, sessions.projects.value.selectedId)
            val deleted = sessions.command(buildJsonObject { put("operation", "delete"); put("id", id) })
            assertTrue(deleted.getValue("deleted").jsonPrimitive.boolean)
            assertEquals(null, sessions.projects.value.selectedId)
            assertFalse(sessions.projects.value.projects.any { it.id == id })
            assertFalse(directory.exists())
            id = null
            DeviceControl.unbindProjects(sessions)
            val owner = DeviceControl.register()
            try {
                val response = LocalSocket().use { socket ->
                    socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").path, LocalSocketAddress.Namespace.FILESYSTEM))
                    socket.soTimeout = 10_000
                    val request = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
                        .put("command", "projects").put("args", JSONObject().put("operation", "list"))
                    socket.outputStream.write((request.toString() + "\n").toByteArray())
                    socket.outputStream.flush()
                    JSONObject(socket.inputStream.bufferedReader().readLine())
                }
                assertFalse(response.getBoolean("ok"))
                assertEquals("unavailable", response.getJSONObject("error").getString("code"))
            } finally {
                DeviceControl.unregister(owner)
            }
        } finally {
            DeviceControl.unbindProjects(sessions)
            id?.let { target -> sessions.command(buildJsonObject { put("operation", "delete"); put("id", target) }) }
            sessions.select(selected)
            sessions.close()
        }
    }

    @Test
    fun deletesSchedulesInBotAndChildFoldersOnly() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        assumeTrue(app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
        val schedules = ScheduleTasks.get(app)
        val cwd = "/projects/schedule-bot-${UUID.randomUUID()}"
        val ids = mutableListOf<String>()
        try {
            for (directory in listOf(cwd, "$cwd/child", "$cwd-other")) {
                val task = schedules.command(UUID.randomUUID().toString(), buildJsonObject {
                    put("operation", "add"); put("cwd", directory); put("at", Instant.now().plusSeconds(3600).toString())
                    put("action", buildJsonObject { put("type", "pi"); put("prompt", "Do your thing.") })
                }).getValue("task").jsonObject
                ids += task.getValue("id").jsonPrimitive.content
            }
            schedules.deleteForDirectory(cwd)
            val remaining = schedules.command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "list") })
                .getValue("tasks").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
            assertFalse(ids[0] in remaining)
            assertFalse(ids[1] in remaining)
            assertTrue(ids[2] in remaining)
        } finally {
            ids.forEach { schedules.command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "delete"); put("id", it) }) }
        }
    }
}
