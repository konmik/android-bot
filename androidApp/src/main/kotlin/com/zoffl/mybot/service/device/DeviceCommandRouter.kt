package com.zoffl.mybot.service.device

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.notifications.NotificationFailure
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projectStore: ProjectStore,
    private val projects: ProjectManager,
    private val schedules: ScheduleTasks,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
) {
    suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> = when (request.command) {
        "apps" -> deviceControl.ownerContext(request.owner).flatMap { hiddenApps.lookup(request.owner, it.policy, request.args) }
        "search-config" -> deviceControl.ownerContext(request.owner).flatMap { readSearchSettings(request.args) }
        "notification" -> deviceControl.ownerContext(request.owner).flatMap { postNotification(request, it.cwd) }
        "projects" -> deviceControl.ownerContext(request.owner).flatMap { runProjectCommand(request.args) }
        "schedule" -> deviceControl.ownerContext(request.owner).flatMap { schedules.command(request.id, request.args) }
        else -> deviceControl.execute(request)
    }

    private suspend fun readSearchSettings(args: JsonObject): Result<JsonElement, DeviceError> {
        if (args.isNotEmpty()) return Result.Failure(DeviceError("invalid_arguments", "Search settings do not accept arguments."))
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
            "list" -> buildJsonObject { put("projects", JsonArray(projects.state.value.projects.map(::projectJson))) }
            "create" -> {
                val name = stringField("name").getOrElse { return Result.Failure(it) }
                val folder = stringField("folder").getOrElse { return Result.Failure(it) }
                val project = projects.createUnselected(name, folder).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("project", projectJson(project)) }
            }
            "delete" -> {
                val folder = stringField("id").getOrElse { return Result.Failure(it) }
                projects.delete(folder).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("deleted", true); put("id", folder) }
            }
            else -> return Result.Failure(DeviceError("invalid_arguments", "Unknown project operation."))
        }
        return Result.Success(result)
    }

    private fun projectJson(project: Project) = buildJsonObject {
        put("id", project.folder); put("name", project.name); put("folder", project.folder); put("cwd", project.cwd)
    }
}
