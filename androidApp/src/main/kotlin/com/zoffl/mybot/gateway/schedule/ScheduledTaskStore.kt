package com.zoffl.mybot.gateway.schedule

import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.gateway.device.IntentLaunchSpec
import com.zoffl.mybot.gateway.device.WireIntentSpec
import com.zoffl.mybot.gateway.device.fromWireIntentSpec
import com.zoffl.mybot.gateway.device.tagIntentExtrasJson
import com.zoffl.mybot.gateway.device.toWireIntentSpec
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.writeAtomically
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
        gate.withLock {
            captureResult({ it.message ?: "Could not read scheduled tasks." }) {
                if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) file.openRead().use {
                    val text = tagIntentExtrasJson(it.readBytes().toString(Charsets.UTF_8))
                    appJson.decodeFromString<List<WireScheduledTask>>(text).map { wire ->
                        val action = when (val a = wire.action) {
                            is WireTaskAction.Pi -> TaskAction.Pi(a.prompt)
                            is WireTaskAction.Shell -> TaskAction.Shell(a.command)
                            is WireTaskAction.AndroidIntent -> TaskAction.AndroidIntent(
                                fromWireIntentSpec(a.intent).getOrElse { err -> return@withLock Result.Failure(err.message) }
                            )
                        }
                        ScheduledTask(
                            wire.id, wire.name, wire.schedule, action,
                            wire.cwd, wire.timeoutSeconds, wire.generation, wire.requestId, wire.status, wire.nextRunAt,
                            wire.lastRun, wire.priorRuns,
                        )
                    }
                } else emptyList()
            }
        }
    }

    suspend fun save(tasks: List<ScheduledTask>): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            file.writeAtomically({ it.message ?: "Could not save scheduled tasks." }) { output ->
                val serialized = tasks.map { task ->
                    val action = when (val a = task.action) {
                        is TaskAction.Pi -> WireTaskAction.Pi(a.prompt)
                        is TaskAction.Shell -> WireTaskAction.Shell(a.command)
                        is TaskAction.AndroidIntent -> WireTaskAction.AndroidIntent(toWireIntentSpec(a.intent))
                    }
                    WireScheduledTask(
                        task.id, task.name, task.schedule, action,
                        task.cwd, task.timeoutSeconds, task.generation, task.requestId, task.status, task.nextRunAt,
                        task.lastRun, task.priorRuns,
                    )
                }
                output.write(appJson.encodeToString(serialized).toByteArray())
            }
        }
    }
}
