package com.zoffl.mybot.service.projects

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import kotlinx.serialization.json.*
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectManager

class ProjectCommands(private val projects: ProjectManager) {
    suspend fun command(args: JsonObject): Result<JsonObject, DeviceError> {
        val operation = args.text("operation").getOrElse { return Result.Failure(it) }
        val value = when (operation) {
            "list" -> buildJsonObject { put("projects", JsonArray(projects.projects.value.projects.map(::describe))) }
            "create" -> {
                val name = args.text("name").getOrElse { return Result.Failure(it) }
                val folder = args.text("folder").getOrElse { return Result.Failure(it) }
                val project = projects.createUnselected(name, folder).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("project", describe(project)) }
            }
            "delete" -> {
                val id = args.text("id").getOrElse { return Result.Failure(it) }
                projects.delete(id).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("deleted", true); put("id", id) }
            }
            else -> return Result.Failure(DeviceError("invalid_arguments", "Unknown project operation."))
        }
        return Result.Success(value)
    }

    private fun describe(project: Project) = buildJsonObject {
        put("id", project.id); put("name", project.name); put("folder", project.folder); put("cwd", "/projects/${project.folder}")
    }

    private fun JsonObject.text(key: String): Result<String, DeviceError> {
        val value = this[key] as? JsonPrimitive
        if (value?.isString != true) return Result.Failure(DeviceError("invalid_arguments", "$key must be a string."))
        return Result.Success(value.content)
    }
}
