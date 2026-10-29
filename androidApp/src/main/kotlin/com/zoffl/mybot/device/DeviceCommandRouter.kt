package com.zoffl.mybot.device

import com.zoffl.mybot.projects.ProjectCommands
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.notifications.UserNotifications
import kotlinx.serialization.json.JsonElement

internal class DeviceCommandRouter(
    private val search: com.zoffl.mybot.search.WebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectCommands,
    private val schedules: ScheduleTasks,
) {
    internal suspend fun execute(request: DeviceRequest): JsonElement {
        return when (request.command) {
            "search" -> {
                DeviceControl.displayPolicy(request.owner)
                search.search(request.args)
            }
            "notification" -> {
                DeviceControl.displayPolicy(request.owner)
                notifications.post(request.id, request.args)
            }
            "projects" -> {
                DeviceControl.displayPolicy(request.owner)
                projects.command(request.args)
            }
            "schedule" -> {
                DeviceControl.displayPolicy(request.owner)
                schedules.command(request.id, request.args)
            }
            else -> DeviceControl.execute(request)
        }
    }
}
