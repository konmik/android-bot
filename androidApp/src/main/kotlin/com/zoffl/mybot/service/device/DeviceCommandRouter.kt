package com.zoffl.mybot.service.device

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.gateway.device.DeviceCommand
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.notifications.NotificationFailure
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduleAccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.cwd
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.schedule.CronExpression
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.stateful.schedule.TaskSchedule
import com.zoffl.mybot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.mybot.stateful.schedule.toDescription
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.primitive
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projectStore: ProjectStore,
    private val projects: ProjectChats,
    private val schedules: ScheduleTasks,
    private val alarms: AndroidScheduleAlarms,
    private val conversations: ProjectSessionRegistry,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
) {
    suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> {
        currentCoroutineContext().ensureActive()
        return when (request.command) {
            "apps" -> deviceControl.ownerContext(request.owner).flatMap { hiddenApps.lookup(request.owner, it.policy, request.args) }
            "search-config" -> deviceControl.ownerContext(request.owner).flatMap { readSearchSettings(request.args) }
            "notification" -> deviceControl.ownerContext(request.owner).flatMap { postNotification(request, it.cwd) }
            "projects" -> deviceControl.ownerContext(request.owner).flatMap { runProjectCommand(request.args) }
            "schedule" -> deviceControl.ownerContext(request.owner).flatMap { runScheduleCommand(request.id, request.args) }
            "status" -> deviceControl.ownerStatus(request.owner).map {
                buildJsonObject { put("connected", it.connected); put("active", it.active); put("owned", it.owned); put("stopped", it.stopped) }
            }
            "release" -> deviceControl.ownerContext(request.owner).flatMap {
                deviceControl.finish(request.owner).join()
                Result.Success(buildJsonObject { put("released", true) })
            }
            else -> runControl(request)
        }
    }

    private fun runScheduleCommand(requestId: String, args: JsonObject): Result<JsonObject, DeviceError> {
        val currentTasks = schedules.tasks().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        return captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid schedule arguments.") }) {
            when (val operation = optionalText(args, "operation").getOrElse { return Result.Failure(it) }) {
                "status" -> scheduleAccessJson(alarms.access())
                "list" -> buildJsonObject {
                    put("tasks", appJson.encodeToJsonElement(currentTasks.map(ScheduledTask::toDescription)))
                    put("exactAlarmsAllowed", alarms.canSchedule())
                }
                "add" -> addSchedule(requestId, args, currentTasks).getOrElse { return Result.Failure(it) }
                "cancel", "delete" -> {
                    val reference = optionalText(args, "id").getOrElse { return Result.Failure(it) } ?: return invalidArguments("id is required.")
                    val id = TaskReference.decode(reference) ?: return invalidArguments("id must be a canonical task reference.")
                    val deleted = operation == "delete"
                    val outcome = if (deleted) schedules.delete(id) else schedules.cancel(id)
                    outcome.getOrElse { return invalidArguments(it) }
                    buildJsonObject { put(if (deleted) "deleted" else "cancelled", true); put("id", reference) }
                }
                else -> return invalidArguments("Unknown schedule operation.")
            }
        }
    }

    private fun addSchedule(requestId: String, args: JsonObject, currentTasks: List<ScheduledTask>): Result<JsonObject, DeviceError> {
        currentTasks.firstOrNull { it.requestId == requestId }?.let {
            return Result.Success(buildJsonObject { put("task", appJson.encodeToJsonElement(it.toDescription())) })
        }
        if (!alarms.canSchedule()) {
            return Result.Failure(DeviceError("permission_required", "Enable Alarms & reminders for ${BuildConfig.APP_NAME} before scheduling tasks.", scheduleAccessJson(alarms.access())))
        }
        val rawCwd = optionalText(args, "cwd").getOrElse { return Result.Failure(it) } ?: return invalidArguments("cwd is required.")
        if (rawCwd.length > 4096 || !rawCwd.startsWith('/') || '\\' in rawCwd || rawCwd.split('/').any { it == ".." || it == "." }) {
            return invalidArguments("cwd must be an absolute Linux path without dot segments.")
        }
        val cwd = canonicalScheduleDirectory(rawCwd)
        if (!conversations.acceptsDirectory(cwd)) return invalidArguments("The project is unavailable.")
        if (listOf("/workspace", "/projects", "/root", "/tmp").none { cwd == it || cwd.startsWith("$it/") }) {
            return invalidArguments("cwd must be inside /workspace, /projects, /root or /tmp.")
        }
        val at = optionalText(args, "at").getOrElse { return Result.Failure(it) }
        val cron = optionalText(args, "cron").getOrElse { return Result.Failure(it) }
        if ((at == null) == (cron == null)) return invalidArguments("Choose exactly one of at or cron.")
        val now = alarms.currentTime()
        val schedule: TaskSchedule
        val next: Instant
        if (at != null) {
            val time = OffsetDateTime.parse(at).toInstant()
            if (time <= now) return invalidArguments("at must be a future timestamp with an offset.")
            schedule = TaskSchedule.At(time.toString())
            next = time
        } else {
            val zone = ZoneId.of(optionalText(args, "timezone").getOrElse { return Result.Failure(it) } ?: ZoneId.systemDefault().id)
            val expression = cron!!
            if (expression.length > 256) return invalidArguments("Cron is too long.")
            next = CronExpression.create(expression).getOrElse { return invalidArguments(it) }.next(now, zone).getOrElse { return invalidArguments(it) }
            schedule = TaskSchedule.Cron(expression, zone.id)
        }
        val rawAction = args["action"] as? JsonObject ?: return invalidArguments("action is required.")
        val action = appJson.decodeFromJsonElement<TaskAction>(rawAction)
        when (action) {
            is TaskAction.Pi -> if (action.prompt.isBlank() || action.prompt.length > 32768) return invalidArguments("Invalid ${BuildConfig.APP_NAME} prompt.")
            is TaskAction.Shell -> if (action.command.isBlank() || action.command.length > 32768) return invalidArguments("Invalid shell command.")
            is TaskAction.AndroidIntent -> DeviceActions.validateScheduledIntent(action.intent).getOrElse { return Result.Failure(it) }
        }
        val timeout = args.primitive("timeoutSeconds")?.long ?: 300
        if (timeout !in 1..3600) return invalidArguments("timeoutSeconds must be between 1 and 3600.")
        val name = optionalText(args, "name").getOrElse { return Result.Failure(it) }
        if (name != null && name.length > 256) return invalidArguments("Task name is too long.")
        val task = schedules.add(requestId, name, schedule, action, cwd, timeout, next).getOrElse { return invalidArguments(it) }
        return Result.Success(buildJsonObject { put("task", appJson.encodeToJsonElement(task.toDescription())) })
    }

    private fun scheduleAccessJson(access: ScheduleAccess) = buildJsonObject {
        put("exactAlarmsAllowed", access.exactAlarmsAllowed)
        put("notificationsAllowed", access.notificationsAllowed)
        put("settingsIntent", buildJsonObject { put("action", access.settingsAction); put("data", access.settingsData) })
    }

    private fun optionalText(args: JsonObject, name: String): Result<String?, DeviceError> {
        val value = args[name] ?: return Result.Success(null)
        if (value !is JsonPrimitive || !value.isString) return invalidArguments("$name must be a string.")
        return Result.Success(value.content)
    }

    private suspend fun runControl(request: DeviceRequest): Result<JsonElement, DeviceError> {
        val policy = deviceControl.displayPolicy(request.owner).getOrElse { return Result.Failure(it) }
        if (request.timeoutMs !in 1..120_000) return invalidArguments("timeoutMs must be between 1 and 120000.")
        if (request.command != "batch") {
            val action = DeviceActions.validate(policy, request.command, request.args).getOrElse { return Result.Failure(it) }
            return deviceControl.execute(request.owner, DeviceCommand(action, request.args, request.timeoutMs))
        }
        val commands = parseBatch(request, policy).getOrElse { return Result.Failure(it) }
        val results = deviceControl.executeBatch(request.owner, commands, request.timeoutMs).getOrElse { return Result.Failure(it) }
        return Result.Success(buildJsonObject {
            put("results", JsonArray(commands.zip(results) { command, result ->
                buildJsonObject { put("command", command.action.command); put("result", result) }
            }))
        })
    }

    private fun parseBatch(request: DeviceRequest, policy: DisplayPolicy): Result<List<DeviceCommand>, DeviceError> {
        val actions = request.args["actions"] as? JsonArray ?: return invalidArguments("batch requires an actions array.")
        if (actions.size !in 1..22) return invalidArguments("A batch requires between 1 and 22 actions.")
        var duration = 0L
        return Result.Success(actions.map { value ->
            val action = value as? JsonObject ?: return invalidArguments("Each batch action must be an object.")
            val command = (action["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return invalidArguments("Each batch action requires a command.")
            val args = if ("args" in action) action["args"] as? JsonObject ?: return invalidArguments("Action args must be an object.") else buildJsonObject {}
            val timeout = if ("timeoutMs" in action) (action["timeoutMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                ?: return invalidArguments("Action timeoutMs must be an integer.") else 10_000L
            if (timeout !in 1..120_000) return invalidArguments("Action timeoutMs must be between 1 and 120000.")
            duration += timeout
            if (duration > request.timeoutMs) return invalidArguments("Batch action timeouts exceed the batch timeout.")
            DeviceCommand(DeviceActions.validate(policy, command, args).getOrElse { return Result.Failure(it) }, args, timeout)
        })
    }

    private fun invalidArguments(message: String) = Result.Failure(DeviceError("invalid_arguments", message))

    private suspend fun readSearchSettings(args: JsonObject): Result<JsonElement, DeviceError> {
        if (args.isNotEmpty()) return invalidArguments("Search settings do not accept arguments.")
        val selection = search.readDefaultEngine().getOrElse {
            return Result.Failure(when (it) {
                DefaultSearchEngineFailure.SettingsUnreadable -> DeviceError("search_failed", "Could not read search settings.")
                DefaultSearchEngineFailure.DefaultUnavailable -> DeviceError("search_not_configured", "Select a default search engine in Web search settings.")
            })
        }
        return Result.Success(buildJsonObject {
            put("engine", selection.id)
            selection.apiKey?.let { put("apiKey", it) }
        })
    }

    private fun postNotification(request: DeviceRequest, cwd: String?): Result<JsonElement, DeviceError> {
        fun requiredText(name: String): Result<String, DeviceError> =
            (request.args[name] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.let { Result.Success(it.content) }
                ?: Result.Failure(DeviceError("invalid_argument", "$name must be a nonempty string."))
        val bot = if ("bot" in request.args) requiredText("bot").getOrElse { return Result.Failure(it) } else null
        val folder = bot ?: cwd?.removePrefix("/projects/")?.takeIf { it != cwd }?.substringBefore('/')
        val projectFolder = folder?.let { target ->
            val exists = projectStore.saved().getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }.projects.any { it.folder == target }
            if (bot != null && !exists) return Result.Failure(DeviceError("unknown_bot", "No bot has folder $bot."))
            target.takeIf { exists }
        }
        val title = requiredText("title").getOrElse { return Result.Failure(it) }
        val body = requiredText("body").getOrElse { return Result.Failure(it) }
        notifications.post(request.id, title, body, projectFolder).handleFailure {
            return Result.Failure(when (it) {
                NotificationFailure.PermissionRequired -> DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings.")
                is NotificationFailure.Failed -> DeviceError("notification_failed", it.message)
            })
        }
        return Result.Success(buildJsonObject { put("posted", true) })
    }

    private suspend fun runProjectCommand(args: JsonObject): Result<JsonElement, DeviceError> {
        fun stringField(key: String): Result<String, DeviceError> =
            (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.let { Result.Success(it.content) }
                ?: Result.Failure(DeviceError("invalid_arguments", "$key must be a string."))
        val result = when (stringField("operation").getOrElse { return Result.Failure(it) }) {
            "list" -> buildJsonObject { put("projects", JsonArray(projects.state.value.projects.projects.map(::projectJson))) }
            "create" -> {
                val name = stringField("name").getOrElse { return Result.Failure(it) }
                val folder = stringField("folder").getOrElse { return Result.Failure(it) }
                val project = projects.create(name, folder).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("project", projectJson(project)) }
            }
            "delete" -> {
                val folder = stringField("id").getOrElse { return Result.Failure(it) }
                deleteProject(folder).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("deleted", true); put("id", folder) }
            }
            else -> return Result.Failure(DeviceError("invalid_arguments", "Unknown project operation."))
        }
        return Result.Success(result)
    }

    private suspend fun deleteProject(folder: String): Result<Unit, String> {
        val project = projects.beginDelete(folder).getOrElse { return Result.Failure(it) }
        var removed = false
        return try {
            schedules.deleteForDirectory(project.cwd).getOrElse { return Result.Failure(it) }
            projects.completeDelete(project).getOrElse { return Result.Failure(it) }
            removed = true
            Result.Success(Unit)
        } finally {
            if (!removed) withContext(NonCancellable) { projects.cancelDelete(project) }
        }
    }

    private fun projectJson(project: Project) = buildJsonObject {
        put("id", project.folder); put("name", project.name); put("folder", project.folder); put("cwd", project.cwd)
    }
}
