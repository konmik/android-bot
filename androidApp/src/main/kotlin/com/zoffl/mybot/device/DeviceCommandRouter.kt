package com.zoffl.mybot.device

import com.zoffl.mybot.projects.ProjectCommands
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.notifications.UserNotifications
import kotlinx.serialization.json.JsonElement
import org.koin.mp.KoinPlatform

object DeviceCommandRouter {
    internal suspend fun execute(request: DeviceRequest): JsonElement {
        return when (request.command) {
            "search" -> {
                DeviceControl.displayPolicy(request.owner)
                KoinPlatform.getKoin().get<com.zoffl.mybot.search.SearchHandler>().search(request.args)
            }
            "notification" -> {
                DeviceControl.displayPolicy(request.owner)
                KoinPlatform.getKoin().get<UserNotifications>().post(request.id, request.args)
            }
            "projects" -> {
                DeviceControl.displayPolicy(request.owner)
                KoinPlatform.getKoin().get<ProjectCommands>().command(request.args)
            }
            "schedule" -> {
                DeviceControl.displayPolicy(request.owner)
                KoinPlatform.getKoin().get<ScheduleTasks>().command(request.id, request.args)
            }
            else -> DeviceControl.execute(request)
        }
    }
}
