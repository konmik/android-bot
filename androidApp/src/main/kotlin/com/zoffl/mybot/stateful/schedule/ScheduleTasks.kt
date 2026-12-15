package com.zoffl.mybot.stateful.schedule

import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskRun
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface ScheduleState {
    data object Loading : ScheduleState
    data class Ready(val tasks: Map<String, ScheduledTask> = emptyMap(), val alarmsRestored: Boolean = false) : ScheduleState
    data class Failed(val error: String) : ScheduleState
}

private data class RunIdentity(val taskId: String, val generation: String, val runId: String)

private fun runningIdentity(task: ScheduledTask): RunIdentity? =
    task.lastRun?.takeIf { it.status == "running" }?.let { RunIdentity(task.id, task.generation, it.id) }

private fun finishRun(task: ScheduledTask, run: TaskRun, status: String, now: Instant, output: String?, error: String?): ScheduledTask =
    task.copy(
        status = if (task.nextRunAt != null) "scheduled" else status,
        lastRun = run.copy(
            status = status,
            finishedAt = now.toString(),
            output = output?.takeLast(16384),
            error = error?.takeLast(4096),
        ),
    )

class ScheduleTasks(
    private val store: ScheduledTaskStore,
    private val alarms: AndroidScheduleAlarms,
    dispatchers: AppDispatchers,
) {
    companion object {
        const val EXACT_ALARM_REQUIRED = "EXACT_ALARM_REQUIRED"
    }

    private val operations = Mutex()
    private val stateful: Stateful<ScheduleState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ScheduleState.Loading,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ScheduleState> = stateful.state

    suspend fun tasks(): Result<List<ScheduledTask>, String> = operations.withLock {
        ensureLoadedLocked().map { it.values.toList() }
    }

    suspend fun add(
        requestId: String,
        name: String?,
        schedule: TaskSchedule,
        action: TaskAction,
        cwd: String,
        timeoutSeconds: Long,
        nextRunAt: Instant,
    ): Result<ScheduledTask, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        current.values.firstOrNull { it.requestId == requestId }?.let { return@withLock Result.Success(it) }
        val allowed = alarms.canSchedule().getOrElse { return@withLock Result.Failure(it) }
        if (!allowed) return@withLock Result.Failure(EXACT_ALARM_REQUIRED)
        val task = ScheduledTask(
            id = UUID.randomUUID().toString(),
            name = name,
            schedule = schedule,
            action = action,
            cwd = cwd,
            timeoutSeconds = timeoutSeconds,
            generation = UUID.randomUUID().toString(),
            requestId = requestId,
            nextRunAt = nextRunAt.toString(),
        )
        saveLocked(current + (task.id to task)).getOrElse { return@withLock Result.Failure(it) }
        arm(task).getOrElse { error ->
            saveLocked(current).handleFailure { }
            return@withLock Result.Failure(error)
        }
        Result.Success(task)
    }

    suspend fun cancel(id: String): Result<Unit, String> = operations.withLock { revokeLocked(id, delete = false) }

    suspend fun delete(id: String): Result<Unit, String> = operations.withLock { revokeLocked(id, delete = true) }

    suspend fun resume(): Result<Unit, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        val ready = state.value as? ScheduleState.Ready
        if (ready == null || !ready.alarmsRestored) return@withLock restoreLocked(current)
        val allowed = alarms.canSchedule().getOrElse { return@withLock Result.Failure(it) }
        if (allowed) {
            for (task in current.values) {
                if (task.status != "cancelled" && task.nextRunAt != null) arm(task).getOrElse { return@withLock Result.Failure(it) }
            }
        }
        Result.Success(Unit)
    }

    suspend fun restore(): Result<Unit, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        restoreLocked(current)
    }

    suspend fun deleteForDirectory(cwd: String): Result<Unit, String> = operations.withLock {
        val directory = canonicalScheduleDirectory(cwd)
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        val matching = current.values.filter {
            val path = canonicalScheduleDirectory(it.cwd)
            path == directory || path.startsWith("$directory/")
        }
        for (task in matching) revokeLocked(task.id, delete = true).getOrElse { return@withLock Result.Failure(it) }
        Result.Success(Unit)
    }

    suspend fun claim(id: String, generation: String, due: String): Result<ScheduledTask?, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        val task = current[id] ?: return@withLock Result.Success(null)
        if (task.status == "cancelled" || task.generation != generation || task.nextRunAt != due) return@withLock Result.Success(null)
        val now = alarms.currentTime()
        val parsedDue = captureResult({ it.message ?: "Invalid due time." }) { Instant.parse(due) }.getOrElse { return@withLock Result.Failure(it) }
        if (parsedDue > now) {
            arm(task).getOrElse { return@withLock Result.Failure(it) }
            return@withLock Result.Success(null)
        }
        val next = (task.schedule as? TaskSchedule.Cron)?.let { nextOccurrence(it, now).getOrElse { return@withLock Result.Failure(it) } }
        if (runningIdentity(task) != null) {
            val advanced = task.copy(nextRunAt = next)
            saveLocked(current + (id to advanced)).getOrElse { return@withLock Result.Failure(it) }
            arm(advanced).getOrElse { return@withLock Result.Failure(it) }
            return@withLock Result.Success(null)
        }
        val run = TaskRun(UUID.randomUUID().toString(), due, now.toString())
        val claimed = task.copy(status = "running", nextRunAt = next, priorRuns = task.priorRuns + listOfNotNull(task.lastRun), lastRun = run)
        saveLocked(current + (id to claimed)).getOrElse { return@withLock Result.Failure(it) }
        arm(claimed).getOrElse { error ->
            finishLocked(claimed, "failed", error = error).handleFailure { }
            return@withLock Result.Failure(error)
        }
        Result.Success(claimed)
    }

    suspend fun finish(task: ScheduledTask, status: String, output: String? = null, error: String? = null): Result<Unit, String> =
        operations.withLock { finishLocked(task, status, output, error) }

    suspend fun requireActive(task: ScheduledTask): Result<ScheduledTask, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        val identity = runningIdentity(task) ?: return@withLock Result.Failure("The task was cancelled.")
        val active = current[identity.taskId]?.takeIf { runningIdentity(it) == identity }
            ?: return@withLock Result.Failure("The task was cancelled.")
        Result.Success(active)
    }

    private suspend fun finishLocked(task: ScheduledTask, status: String, output: String? = null, error: String? = null): Result<Unit, String> {
        val current = ensureLoadedLocked().getOrElse { return Result.Failure(it) }
        val identity = runningIdentity(task) ?: return Result.Success(Unit)
        val active = current[identity.taskId]?.takeIf { runningIdentity(it) == identity } ?: return Result.Success(Unit)
        val run = active.lastRun ?: return Result.Success(Unit)
        val finished = finishRun(active, run, status, alarms.currentTime(), output, error)
        return saveLocked(current + (active.id to finished))
    }

    private suspend fun restoreLocked(current: Map<String, ScheduledTask>): Result<Unit, String> {
        stateful.update { if (this is ScheduleState.Ready) copy(alarmsRestored = false) else this }
        val now = alarms.currentTime()
        val allowed = alarms.canSchedule().getOrElse { return Result.Failure(it) }
        val restored = current.toMutableMap()
        for ((id, original) in current) {
            if (original.status == "cancelled" || original.nextRunAt == null) continue
            val task = if (original.schedule is TaskSchedule.Cron) {
                original.copy(nextRunAt = nextOccurrence(original.schedule, now).getOrElse { return Result.Failure(it) })
            } else original
            restored[id] = task
            if (allowed) arm(task).getOrElse { return Result.Failure(it) }
        }
        return saveLocked(restored, alarmsRestored = true)
    }

    private suspend fun revokeLocked(id: String, delete: Boolean): Result<Unit, String> {
        val current = ensureLoadedLocked().getOrElse { return Result.Failure(it) }
        val task = current[id] ?: return Result.Success(Unit)
        val cancelled = task.copy(
            status = "cancelled",
            nextRunAt = null,
            generation = UUID.randomUUID().toString(),
            lastRun = task.lastRun?.let {
                if (it.status == "running") it.copy(status = "cancelled", finishedAt = alarms.currentTime().toString()) else it
            },
        )
        val updated = current + (id to cancelled)
        saveLocked(updated).getOrElse { return Result.Failure(it) }
        alarms.cancel(task.id, task.generation, task.nextRunAt).getOrElse { return Result.Failure(it) }
        if (delete) saveLocked(updated - id).getOrElse { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private suspend fun ensureLoadedLocked(): Result<Map<String, ScheduledTask>, String> {
        when (val current = state.value) {
            is ScheduleState.Ready -> return Result.Success(current.tasks)
            is ScheduleState.Failed -> return Result.Failure(current.error)
            ScheduleState.Loading -> Unit
        }
        return when (val loaded = store.load()) {
            is Result.Failure -> {
                stateful.update { ScheduleState.Failed(loaded.error) }
                Result.Failure(loaded.error)
            }
            is Result.Success -> {
                val original = loaded.value.associateBy { it.id }
                val recovered = original.mapValues { (_, task) ->
                    val run = task.lastRun
                    if (run?.status == "running") task.copy(
                        status = if (task.nextRunAt == null) "interrupted" else "scheduled",
                        lastRun = run.copy(
                            status = "interrupted",
                            finishedAt = alarms.currentTime().toString(),
                            error = "The app process stopped during this run. The action will not be replayed.",
                        ),
                    ) else task
                }
                if (recovered != original) {
                    saveLocked(recovered, alarmsRestored = false).handleFailure { error ->
                        stateful.update { ScheduleState.Failed(error) }
                        return Result.Failure(error)
                    }
                } else {
                    stateful.update { ScheduleState.Ready(tasks = recovered, alarmsRestored = false) }
                }
                Result.Success(recovered)
            }
        }
    }

    private suspend fun arm(task: ScheduledTask): Result<Unit, String> =
        if (task.nextRunAt == null) alarms.cancel(task.id, task.generation, task.nextRunAt)
        else alarms.arm(task.id, task.generation, task.nextRunAt, alarms.currentTime())

    private suspend fun saveLocked(
        next: Map<String, ScheduledTask>,
        alarmsRestored: Boolean = (state.value as? ScheduleState.Ready)?.alarmsRestored == true,
    ): Result<Unit, String> {
        store.save(next.values.toList()).handleFailure { return Result.Failure(it) }
        stateful.update { ScheduleState.Ready(tasks = next, alarmsRestored = alarmsRestored) }
        return Result.Success(Unit)
    }

    private fun nextOccurrence(cron: TaskSchedule.Cron, now: Instant): Result<String, String> {
        val parsed = CronExpression.create(cron.cron).getOrElse { return Result.Failure(it) }
        val zone = captureResult({ it.message ?: "Invalid cron timezone." }) { ZoneId.of(cron.timezone) }.getOrElse { return Result.Failure(it) }
        return parsed.next(now, zone).map(Instant::toString)
    }
}
