package com.zoffl.android.bot.gateway.schedule

import android.app.Application
import android.util.AtomicFile
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.WireIntentSpec
import com.zoffl.android.bot.gateway.device.fromWireIntentSpec
import com.zoffl.android.bot.gateway.device.tagIntentExtrasJson
import com.zoffl.android.bot.gateway.device.toWireIntentSpec
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.writeAtomically
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface TaskSchedule {
    @Serializable @SerialName("at") data class At(val at: String) : TaskSchedule
    @Serializable @SerialName("cron") data class Cron(val cron: String, val timezone: String) : TaskSchedule
}

sealed interface TaskAction {
    data class Pi(val prompt: String) : TaskAction
    data class Shell(val command: String) : TaskAction
    data class AndroidIntent(val intent: IntentLaunchSpec) : TaskAction
}

@Serializable
data class TaskRun(
    val id: String, val due: String, val startedAt: String, val status: String = "running",
    val finishedAt: String? = null, val output: String? = null, val error: String? = null,
)

data class ScheduledTask(
    val id: String, val name: String? = null, val schedule: TaskSchedule, val action: TaskAction,
    val cwd: String, val timeoutSeconds: Long = 300, val generation: String, val requestId: String,
    val status: String = "scheduled", val nextRunAt: String? = null,
    val lastRun: TaskRun? = null, val priorRuns: List<TaskRun> = emptyList(),
)

@Serializable
private sealed interface WireTaskAction {
    @Serializable @SerialName("pi") data class Pi(val prompt: String) : WireTaskAction
    @Serializable @SerialName("shell") data class Shell(val command: String) : WireTaskAction
    @Serializable @SerialName("intent") data class AndroidIntent(val intent: WireIntentSpec) : WireTaskAction
}

@Serializable
private data class WireScheduledTask(
    val id: String, val name: String? = null, val schedule: TaskSchedule, val action: WireTaskAction,
    val cwd: String, val timeoutSeconds: Long = 300, val generation: String, val requestId: String,
    val status: String = "scheduled", val nextRunAt: String? = null,
    val lastRun: TaskRun? = null, val priorRuns: List<TaskRun> = emptyList(),
)

class ScheduledTaskStore(app: Application, private val dispatchers: AppDispatchers) {
    private val file = AtomicFile(File(app.filesDir, "scheduled-tasks.json"))
    private val gate = Mutex()

    suspend fun load(): Result<List<ScheduledTask>, String> = withContext(dispatchers.io) {
        gate.withLock { loadLocked() }
    }

    suspend fun save(tasks: List<ScheduledTask>): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { saveLocked(tasks) }
    }

    private fun loadLocked(): Result<List<ScheduledTask>, String> =
        captureResult(::readTasksError) { readTasksFromFile() }.getOrElse { Result.Failure(it) }

    private fun readTasksError(error: Exception): String = error.message ?: "Could not read scheduled tasks."

    private fun readTasksFromFile(): Result<List<ScheduledTask>, String> {
        if (!hasStoredTasksFile()) return Result.Success(emptyList())
        val text = file.openRead().use { tagIntentExtrasJson(it.readBytes().toString(Charsets.UTF_8)) }
        return decodeWireTasks(appJson.decodeFromString(text))
    }

    private fun hasStoredTasksFile(): Boolean =
        file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    private fun decodeWireTasks(wireTasks: List<WireScheduledTask>): Result<List<ScheduledTask>, String> {
        val tasks = mutableListOf<ScheduledTask>()
        for (wire in wireTasks) {
            val decoded = decodeWireTask(wire)
            if (decoded is Result.Failure) return decoded
            tasks.add((decoded as Result.Success).value)
        }
        return Result.Success(tasks)
    }

    private fun decodeWireTask(wire: WireScheduledTask): Result<ScheduledTask, String> {
        val action = decodeWireAction(wire.action)
        if (action is Result.Failure) return action
        return Result.Success(
            ScheduledTask(
                wire.id, wire.name, wire.schedule, (action as Result.Success).value,
                wire.cwd, wire.timeoutSeconds, wire.generation, wire.requestId, wire.status, wire.nextRunAt,
                wire.lastRun, wire.priorRuns,
            ),
        )
    }

    private fun decodeWireAction(action: WireTaskAction): Result<TaskAction, String> = when (action) {
        is WireTaskAction.Pi -> Result.Success(TaskAction.Pi(action.prompt))
        is WireTaskAction.Shell -> Result.Success(TaskAction.Shell(action.command))
        is WireTaskAction.AndroidIntent -> decodeIntentAction(action.intent)
    }

    private fun decodeIntentAction(spec: WireIntentSpec): Result<TaskAction, String> =
        when (val decoded = fromWireIntentSpec(spec)) {
            is Result.Failure -> Result.Failure(decoded.error.message)
            is Result.Success -> Result.Success(TaskAction.AndroidIntent(decoded.value))
        }

    private fun saveLocked(tasks: List<ScheduledTask>): Result<Unit, String> =
        file.writeAtomically(::saveTasksError) { output ->
            val serialized = tasks.map(::toWireTask)
            output.write(appJson.encodeToString(serialized).toByteArray())
        }

    private fun saveTasksError(error: Exception): String = error.message ?: "Could not save scheduled tasks."

    private fun toWireTask(task: ScheduledTask): WireScheduledTask = WireScheduledTask(
        task.id, task.name, task.schedule, toWireAction(task.action),
        task.cwd, task.timeoutSeconds, task.generation, task.requestId, task.status, task.nextRunAt,
        task.lastRun, task.priorRuns,
    )

    private fun toWireAction(action: TaskAction): WireTaskAction = when (action) {
        is TaskAction.Pi -> WireTaskAction.Pi(action.prompt)
        is TaskAction.Shell -> WireTaskAction.Shell(action.command)
        is TaskAction.AndroidIntent -> WireTaskAction.AndroidIntent(toWireIntentSpec(action.intent))
    }
}
