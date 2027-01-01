package com.zoffl.android.bot.schedule

import android.content.Intent
import android.provider.Settings
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.mockScheduledConversations
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduleAccess
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.handler.device.ScheduleCommandHandler
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.map
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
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
        val analytics = mockAppAnalytics()
        val scheduleCommands = ScheduleCommandHandler(schedules, alarms, mockScheduledConversations(location, session), analytics)
        val result = DeviceCommandHandler(
            mockk(), mockk(), projects, scheduleCommands,
            control, mockk(), analytics,
            mockk { every { events } returns emptyFlow() },
            mockDispatchers(dispatcher),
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
        every { state } returns MutableStateFlow(AdbSetupState(enabled = true, started = true))
        coEvery { start() } returns false
        coEvery { awaitConnection() } returns Result.Success(Unit)
    },
    virtualScreenSettings: VirtualScreenSettings = mockk { coEvery { ensureLoaded() } returns Result.Success(Unit) },
    socketGateway: DeviceSocketGateway = mockk {
        coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("test-socket"))
        coEvery { release(any()) } just Runs
    },
    action: suspend (ScheduleTestFixture, ScheduleTasks, ScheduleService) -> Unit,
) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    Dispatchers.setMain(dispatcher)
    val fixture = ScheduleTestFixture(root, dispatcher)
    val schedules = fixture.schedules()
    val controller = ServiceController.of(
        ScheduleService(
            schedules, setup, virtualScreenSettings, socketGateway, fixture.projects, fixture.launcher, fixture.control,
            ProjectLock(mockDispatchers()), ScheduleWakeLock(fixture.app), mockDispatchers(dispatcher, Dispatchers.Main.immediate),
            mockAppAnalytics(),
            mockCrashReporter(),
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
