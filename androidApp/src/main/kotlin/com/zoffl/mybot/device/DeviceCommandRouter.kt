package com.zoffl.mybot.device

import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.projects.ProjectCommands
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.notifications.UserNotifications
import kotlinx.serialization.json.JsonElement
import com.zoffl.mybot.search.WebSearch

class DeviceCommandRouter(
    private val search: WebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectCommands,
    private val schedules: ScheduleTasks,
    private val deviceControl: DeviceControl,
) {
    suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> {
        return when (request.command) {
            "search" -> {
                deviceControl.displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
                search.search(request.args)
            }
            "notification" -> {
                deviceControl.displayPolicy(request.owner).handleFailure { return Result.Failure(it) }
                notifications.post(request.id, request.args)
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
