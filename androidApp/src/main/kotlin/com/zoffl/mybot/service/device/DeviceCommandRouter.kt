package com.zoffl.mybot.service.device

import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.service.projects.ProjectCommands
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.gateway.notifications.UserNotifications
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.AndroidDeviceControl

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectCommands,
    private val schedules: ScheduleTasks,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
) {
    suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> {
        return when (request.command) {
            "apps" -> {
                deviceControl.displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
                hiddenApps.lookup(request.owner, request.args)
            }
            "search-config" -> {
                deviceControl.displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
                if (request.args.isNotEmpty()) return Result.Failure(DeviceError("invalid_arguments", "Search settings do not accept arguments."))
                val selection = search.readDefaultEngine().getOrElse {
                    return Result.Failure(when (it) {
                        DefaultSearchEngineFailure.SettingsUnreadable -> DeviceError("search_failed", "Could not read search settings.")
                        DefaultSearchEngineFailure.DefaultUnavailable -> DeviceError("search_not_configured", "Select a default search engine in Web search settings.")
                    })
                }
                Result.Success(buildJsonObject {
                    put("engine", selection.id)
                    selection.apiKey?.let { put("apiKey", it) }
                })
            }
            "notification" -> {
                val owner = deviceControl.ownerContext(request.owner).getOrElse { return Result.Failure(it) }
                notifications.post(request.id, request.args, owner.cwd)
            }
            "projects" -> {
                deviceControl.displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
                projects.command(request.args)
            }
            "schedule" -> {
                deviceControl.displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
                schedules.command(request.id, request.args)
            }
            else -> deviceControl.execute(request)
        }
    }
}
