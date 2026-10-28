package com.zoffl.mybot.projects

import com.zoffl.mybot.device.DeviceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

class ProjectCommands internal constructor(private val projects: ProjectManager) {
    suspend fun command(args: JsonObject): JsonObject = try {
        when (args.text("operation")) {
            "list" -> buildJsonObject { put("projects", JsonArray(projects.projects.value.projects.map(::describe))) }
            "create" -> buildJsonObject { put("project", describe(projects.createUnselected(args.text("name"), args.text("folder")))) }
            "delete" -> {
                val id = args.text("id")
                projects.delete(id)
                buildJsonObject { put("deleted", true); put("id", id) }
            }
            else -> throw IllegalArgumentException("Unknown project operation.")
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw DeviceFailure("invalid_arguments", error.message ?: "Invalid project arguments.")
    }

    private fun describe(project: Project) = buildJsonObject {
        put("id", project.id)
        put("name", project.name)
        put("folder", project.folder)
        put("cwd", "/projects/${project.folder}")
    }

    private fun JsonObject.text(key: String): String {
        val value = this[key] as? JsonPrimitive
        require(value?.isString == true) { "$key must be a string." }
        return value.content
    }
}
