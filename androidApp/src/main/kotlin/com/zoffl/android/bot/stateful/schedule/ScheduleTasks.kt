package com.zoffl.android.bot.stateful.schedule

import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.stateful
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

data class AddedScheduledTask(val task: ScheduledTask, val created: Boolean)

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
    ): Result<AddedScheduledTask, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        current.values.firstOrNull { it.requestId == requestId }?.let {
            return@withLock Result.Success(AddedScheduledTask(it, created = false))
        }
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
        Result.Success(AddedScheduledTask(task, created = true))
    }

    suspend fun cancel(id: String): Result<Boolean, String> = operations.withLock { revokeLocked(id, delete = false) }

    suspend fun delete(id: String): Result<Boolean, String> = operations.withLock { revokeLocked(id, delete = true) }

    suspend fun resume(): Result<Unit, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        if (!isAlarmsRestored()) return@withLock restoreLocked(current)
        armAllIfAllowed(current.values)
    }

    private fun isAlarmsRestored(): Boolean {
        val ready = state.value as? ScheduleState.Ready
        return ready != null && ready.alarmsRestored
    }

    private suspend fun armAllIfAllowed(tasks: Collection<ScheduledTask>): Result<Unit, String> {
        val allowed = alarms.canSchedule().getOrElse { return Result.Failure(it) }
        if (!allowed) return Result.Success(Unit)
        return armActiveTasks(tasks)
    }

    private suspend fun armActiveTasks(tasks: Collection<ScheduledTask>): Result<Unit, String> {
        for (task in tasks) {
            if (isTaskSchedulable(task)) {
                arm(task).getOrElse { return Result.Failure(it) }
            }
        }
        return Result.Success(Unit)
    }

    private fun isTaskSchedulable(task: ScheduledTask): Boolean =
        task.status != "cancelled" && task.nextRunAt != null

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
        if (!matchesClaimTarget(task, generation, due)) return@withLock Result.Success(null)
        claimMatchingTask(current, task, due)
    }

    private fun matchesClaimTarget(task: ScheduledTask, generation: String, due: String): Boolean =
        task.status != "cancelled" && task.generation == generation && task.nextRunAt == due

    private suspend fun claimMatchingTask(
        current: Map<String, ScheduledTask>,
        task: ScheduledTask,
        due: String,
    ): Result<ScheduledTask?, String> {
        val now = alarms.currentTime()
        val parsedDue = parseDueTime(due).getOrElse { return Result.Failure(it) }
        if (parsedDue > now) return arm(task).map { null }
        return claimDueTask(current, task, due, now)
    }

    private suspend fun claimDueTask(
        current: Map<String, ScheduledTask>,
        task: ScheduledTask,
        due: String,
        now: Instant,
    ): Result<ScheduledTask?, String> {
        val next = resolveNextRunAt(task.schedule, now).getOrElse { return Result.Failure(it) }
        return if (runningIdentity(task) != null) {
            advanceRunningTask(current, task, next)
        } else {
            startClaimedRun(current, task, due, now, next)
        }
    }

    private fun parseDueTime(due: String): Result<Instant, String> =
        captureResult(::dueTimeError) { Instant.parse(due) }

    private fun dueTimeError(error: Exception): String = error.message ?: "Invalid due time."

    private fun resolveNextRunAt(schedule: TaskSchedule, now: Instant): Result<String?, String> =
        if (schedule is TaskSchedule.Cron) nextOccurrence(schedule, now) else Result.Success(null)

    private suspend fun advanceRunningTask(
        current: Map<String, ScheduledTask>,
        task: ScheduledTask,
        next: String?,
    ): Result<ScheduledTask?, String> {
        val advanced = task.copy(nextRunAt = next)
        saveLocked(current + (task.id to advanced)).getOrElse { return Result.Failure(it) }
        return arm(advanced).map { null }
    }

    private suspend fun startClaimedRun(
        current: Map<String, ScheduledTask>,
        task: ScheduledTask,
        due: String,
        now: Instant,
        next: String?,
    ): Result<ScheduledTask?, String> {
        val run = TaskRun(UUID.randomUUID().toString(), due, now.toString())
        val claimed = task.copy(
            status = "running",
            nextRunAt = next,
            priorRuns = task.priorRuns + listOfNotNull(task.lastRun),
            lastRun = run,
        )
        saveLocked(current + (task.id to claimed)).getOrElse { return Result.Failure(it) }
        arm(claimed).getOrElse { error ->
            finishLocked(claimed, "failed", error = error).handleFailure { }
            return Result.Failure(error)
        }
        return Result.Success(claimed)
    }

    suspend fun finish(task: ScheduledTask, status: String, output: String? = null, error: String? = null): Result<Boolean, String> =
        operations.withLock { finishLocked(task, status, output, error) }

    suspend fun requireActive(task: ScheduledTask): Result<ScheduledTask, String> = operations.withLock {
        val current = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
        val identity = runningIdentity(task) ?: return@withLock Result.Failure("The task was cancelled.")
        val active = current[identity.taskId]?.takeIf { runningIdentity(it) == identity }
            ?: return@withLock Result.Failure("The task was cancelled.")
        Result.Success(active)
    }

    private suspend fun finishLocked(task: ScheduledTask, status: String, output: String? = null, error: String? = null): Result<Boolean, String> {
        val current = ensureLoadedLocked().getOrElse { return Result.Failure(it) }
        val active = findActiveRunningTask(current, task) ?: return Result.Success(false)
        return finishActiveRunLocked(current, active, status, output, error)
    }

    private fun findActiveRunningTask(current: Map<String, ScheduledTask>, task: ScheduledTask): ScheduledTask? {
        val identity = runningIdentity(task) ?: return null
        return matchingRunningTask(current[identity.taskId], identity)
    }

    private fun matchingRunningTask(candidate: ScheduledTask?, identity: RunIdentity): ScheduledTask? {
        if (candidate == null) return null
        return taskWithMatchingIdentity(candidate, identity)
    }

    private fun taskWithMatchingIdentity(candidate: ScheduledTask, identity: RunIdentity): ScheduledTask? =
        if (runningIdentity(candidate) == identity) candidate else null

    private suspend fun finishActiveRunLocked(
        current: Map<String, ScheduledTask>,
        active: ScheduledTask,
        status: String,
        output: String?,
        error: String?,
    ): Result<Boolean, String> {
        val run = active.lastRun ?: return Result.Success(false)
        val finished = finishRun(active, run, status, alarms.currentTime(), output, error)
        return saveLocked(current + (active.id to finished)).map { true }
    }

    private suspend fun restoreLocked(current: Map<String, ScheduledTask>): Result<Unit, String> {
        stateful.update { markAlarmsNotRestored(this) }
        val now = alarms.currentTime()
        val allowed = alarms.canSchedule().getOrElse { return Result.Failure(it) }
        val restored = restoreTasksMap(current, now, allowed).getOrElse { return Result.Failure(it) }
        return saveLocked(restored, alarmsRestored = true)
    }

    private fun markAlarmsNotRestored(state: ScheduleState): ScheduleState =
        if (state is ScheduleState.Ready) state.copy(alarmsRestored = false) else state

    private suspend fun restoreTasksMap(
        current: Map<String, ScheduledTask>,
        now: Instant,
        allowed: Boolean,
    ): Result<Map<String, ScheduledTask>, String> {
        val restored = current.toMutableMap()
        for ((id, original) in current) {
            val updated = restoreSingleTask(original, now, allowed).getOrElse { return Result.Failure(it) }
            restored[id] = updated
        }
        return Result.Success(restored)
    }

    private suspend fun restoreSingleTask(
        original: ScheduledTask,
        now: Instant,
        allowed: Boolean,
    ): Result<ScheduledTask, String> {
        if (!isTaskSchedulable(original)) return Result.Success(original)
        return refreshAndArmTask(original, now, allowed)
    }

    private suspend fun refreshAndArmTask(
        original: ScheduledTask,
        now: Instant,
        allowed: Boolean,
    ): Result<ScheduledTask, String> {
        val task = refreshTaskSchedule(original, now).getOrElse { return Result.Failure(it) }
        if (allowed) arm(task).getOrElse { return Result.Failure(it) }
        return Result.Success(task)
    }

    private fun refreshTaskSchedule(original: ScheduledTask, now: Instant): Result<ScheduledTask, String> {
        val schedule = original.schedule
        if (schedule !is TaskSchedule.Cron) return Result.Success(original)
        return nextOccurrence(schedule, now).map { original.copy(nextRunAt = it) }
    }

    private suspend fun revokeLocked(id: String, delete: Boolean): Result<Boolean, String> {
        val current = ensureLoadedLocked().getOrElse { return Result.Failure(it) }
        val task = current[id] ?: return Result.Success(false)
        if (!delete && task.status == "cancelled") return Result.Success(false)
        return persistRevocationLocked(current, task, delete)
    }

    private suspend fun persistRevocationLocked(
        current: Map<String, ScheduledTask>,
        task: ScheduledTask,
        delete: Boolean,
    ): Result<Boolean, String> {
        val updated = current + (task.id to cancelledTask(task))
        saveLocked(updated).getOrElse { return Result.Failure(it) }
        alarms.cancel(task.id, task.generation, task.nextRunAt).getOrElse { return Result.Failure(it) }
        if (delete) saveLocked(updated - task.id).getOrElse { return Result.Failure(it) }
        return Result.Success(true)
    }

    private fun cancelledTask(task: ScheduledTask): ScheduledTask = task.copy(
        status = "cancelled",
        nextRunAt = null,
        generation = UUID.randomUUID().toString(),
        lastRun = task.lastRun?.let(::cancelledRunIfRunning),
    )

    private fun cancelledRunIfRunning(run: TaskRun): TaskRun =
        if (run.status == "running") run.copy(status = "cancelled", finishedAt = alarms.currentTime().toString()) else run

    private suspend fun ensureLoadedLocked(): Result<Map<String, ScheduledTask>, String> {
        when (val current = state.value) {
            is ScheduleState.Ready -> return Result.Success(current.tasks)
            is ScheduleState.Failed -> return Result.Failure(current.error)
            ScheduleState.Loading -> Unit
        }
        return loadTasksFromStore()
    }

    private suspend fun loadTasksFromStore(): Result<Map<String, ScheduledTask>, String> =
        when (val loaded = store.load()) {
            is Result.Failure -> {
                stateful.update { ScheduleState.Failed(loaded.error) }
                Result.Failure(loaded.error)
            }
            is Result.Success -> persistRecoveredTasks(loaded.value.associateBy { it.id })
        }

    private suspend fun persistRecoveredTasks(original: Map<String, ScheduledTask>): Result<Map<String, ScheduledTask>, String> {
        val recovered = recoverInterruptedTasks(original)
        if (recovered == original) {
            stateful.update { ScheduleState.Ready(tasks = recovered, alarmsRestored = false) }
            return Result.Success(recovered)
        }
        saveLocked(recovered, alarmsRestored = false).handleFailure { error ->
            stateful.update { ScheduleState.Failed(error) }
            return Result.Failure(error)
        }
        return Result.Success(recovered)
    }

    private fun recoverInterruptedTasks(tasks: Map<String, ScheduledTask>): Map<String, ScheduledTask> =
        tasks.mapValues { (_, task) -> recoverInterruptedTask(task) }

    private fun recoverInterruptedTask(task: ScheduledTask): ScheduledTask {
        val run = task.lastRun
        if (run == null || run.status != "running") return task
        return task.copy(
            status = if (task.nextRunAt == null) "interrupted" else "scheduled",
            lastRun = run.copy(
                status = "interrupted",
                finishedAt = alarms.currentTime().toString(),
                error = "The app process stopped during this run. The action will not be replayed.",
            ),
        )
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
