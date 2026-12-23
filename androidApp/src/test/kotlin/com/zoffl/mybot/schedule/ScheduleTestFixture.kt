package com.zoffl.mybot.schedule

import android.content.Intent
import android.provider.Settings
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.fixtures.mockScheduledConversations
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.decodeDeviceRequest
import com.zoffl.mybot.gateway.device.encodeDeviceResponse
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduleAccess
import com.zoffl.mybot.gateway.schedule.ScheduleWakeLock
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.service.schedule.ScheduleService
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController

class ScheduleTestFixture(
    val root: File,
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(),
) {
    val app = spyk(RuntimeEnvironment.getApplication()) {
        every { filesDir } returns root
    }
    val store = ScheduledTaskStore(app, mockDispatchers(dispatcher))
    val control = DeviceTestOwners(dispatcher).deviceControl
    private val owner = control.register(DisplayPolicy.VirtualOnly)
    val launcher = mockk<LinuxProcesses>()
    var allowed = true
    var alarmFailure: String? = null
    var permissionFailure: RuntimeException? = null
    val armed = linkedMapOf<String, String?>()
    private val alarms = mockk<AndroidScheduleAlarms> {
        every { currentTime() } answers { now }
        coEvery { canSchedule() } answers {
            permissionFailure?.let { Result.Failure(it.message ?: "Could not check exact alarm permission.") } ?: Result.Success(allowed)
        }
        coEvery { access() } coAnswers {
            canSchedule().map { ScheduleAccess(it, true, Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${app.packageName}") }
        }
        coEvery { arm(any(), any(), any(), any()) } answers {
            val id = firstArg<String>()
            val nextRunAt = thirdArg<String?>()
            alarmFailure?.let { Result.Failure(it) } ?: run {
                armed[id] = nextRunAt
                Result.Success(Unit)
            }
        }
        coEvery { cancel(any(), any(), any()) } answers {
            val id = firstArg<String>()
            alarmFailure?.let { Result.Failure(it) } ?: run {
                armed.remove(id)
                Result.Success(Unit)
            }
        }
    }
    var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    var executions = 0
    var runPrompt: suspend () -> Result<String?, String> = { Result.Success(null) }
    private val location = SessionLocation("session", "/workspace", ConversationOrigin.OpenChat)
    private val session = mockk<ProjectSession> {
        coEvery { runScheduledTurn("Read calendar") } coAnswers {
            executions++
            runPrompt()
        }
    }
    val projects = mockk<ProjectChats> {
        coEvery { runScheduledTurn("/workspace", "Read calendar") } coAnswers {
            executions++
            runPrompt()
        }
    }

    fun schedules() = ScheduleTasks(ScheduledTaskStore(app, mockDispatchers(dispatcher)), alarms, mockDispatchers())

    suspend fun command(schedules: ScheduleTasks, requestId: String, args: JsonObject): Result<JsonObject, DeviceError> {
        val raw = buildJsonObject {
            put("id", requestId); put("owner", owner); put("command", "schedule"); put("args", args)
        }.toString()
        val request = when (val decoded = decodeDeviceRequest(raw)) {
            is Result.Failure -> return Result.Failure(decoded.error.error)
            is Result.Success -> decoded.value
        }
        val result = DeviceCommandRouter(
            mockk(), mockk(), projects, schedules, alarms,
            mockScheduledConversations(location, session), control, mockk(),
        ).execute(request)
        return result.map {
            appJson.parseToJsonElement(encodeDeviceResponse(requestId, Result.Success(it))).jsonObject.getValue("result").jsonObject
        }
    }

    suspend fun add(schedules: ScheduleTasks, requestId: String = "request") = command(schedules, requestId, buildJsonObject {
        put("operation", "add"); put("cwd", "/workspace"); put("at", "2026-01-02T00:00:00Z")
        put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
    })

    suspend fun addIntent(schedules: ScheduleTasks) = command(schedules, "intent", buildJsonObject {
        put("operation", "add"); put("cwd", "/workspace"); put("at", "2026-01-02T00:00:00Z")
        put("timeoutSeconds", 1)
        put("action", buildJsonObject {
            put("type", "intent")
            put("intent", buildJsonObject { put("action", "android.settings.SETTINGS") })
        })
    })

    suspend fun addShell(schedules: ScheduleTasks) = command(schedules, "shell", buildJsonObject {
        put("operation", "add"); put("cwd", "/workspace"); put("at", "2026-01-02T00:00:00Z")
        put("action", buildJsonObject { put("type", "shell"); put("command", "echo ok") })
    })

    suspend fun list(schedules: ScheduleTasks) = command(schedules, "list", buildJsonObject { put("operation", "list") })
        .assertSuccess().getValue("tasks").jsonArray

    suspend fun task(schedules: ScheduleTasks): ScheduledTask = ScheduledTaskStore(app, mockDispatchers(dispatcher)).load().assertSuccess().single()

    suspend fun alter(schedules: ScheduleTasks, operation: String, id: String) = command(schedules, operation, buildJsonObject {
        put("operation", operation); put("id", TaskReference.encode(id))
    })
}

@OptIn(ExperimentalCoroutinesApi::class)
suspend fun TestScope.withScheduleService(
    root: File,
    setup: AndroidAdbSetup = mockk {
        coEvery { start() } returns false
        coEvery { awaitConnection() } returns Result.Success(Unit)
    },
    virtualScreenSettings: VirtualScreenSettings = mockk { coEvery { ensureLoaded() } returns Unit },
    socketServer: DeviceSocketServer = mockk { coEvery { start() } returns Result.Success(Unit) },
    action: suspend (ScheduleTestFixture, ScheduleTasks, ScheduleService) -> Unit,
) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    val fixture = ScheduleTestFixture(root, dispatcher)
    val schedules = fixture.schedules()
    val controller = ServiceController.of(
        ScheduleService(
            schedules, setup, virtualScreenSettings, socketServer, fixture.projects, fixture.launcher, fixture.control,
            ProjectLock(mockDispatchers()), ScheduleWakeLock(fixture.app), mockDispatchers(dispatcher, Dispatchers.Main.immediate),
        ),
        Intent(),
    )
    try {
        controller.create()
        action(fixture, schedules, controller.get())
    } finally {
        controller.destroy()
        runCurrent()
        Dispatchers.resetMain()
    }
}

fun dueScheduleIntent(task: ScheduledTask) = Intent().putExtra("id", task.id)
    .putExtra("generation", task.generation).putExtra("due", task.nextRunAt)
