package com.zoffl.mybot.service.projects

import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.serialization.json.*
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.Serializable

@Serializable
private data class ProjectDescription(val id: String, val name: String, val folder: String, val cwd: String)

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
                val project = projects.projects.value.projects.singleOrNull { it.folder == id }
                    ?: return Result.Failure(DeviceError("invalid_arguments", "Project not found."))
                projects.delete(project.id).getOrElse { return Result.Failure(DeviceError("invalid_arguments", it)) }
                buildJsonObject { put("deleted", true); put("id", id) }
            }
            else -> return Result.Failure(DeviceError("invalid_arguments", "Unknown project operation."))
        }
        return Result.Success(value)
    }

    private fun describe(project: Project) = appJson.encodeToJsonElement(
        ProjectDescription(project.folder, project.name, project.folder, "/projects/${project.folder}"),
    )

    private fun JsonObject.text(key: String): Result<String, DeviceError> {
        val value = this[key] as? JsonPrimitive
        if (value?.isString != true) return Result.Failure(DeviceError("invalid_arguments", "$key must be a string."))
        return Result.Success(value.content)
    }
}
