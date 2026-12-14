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
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projectStore: ProjectStore,
    private val projects: ProjectChats,
    private val schedules: ScheduleTasks,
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
            "schedule" -> deviceControl.ownerContext(request.owner).flatMap { schedules.command(request.id, request.args) }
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
