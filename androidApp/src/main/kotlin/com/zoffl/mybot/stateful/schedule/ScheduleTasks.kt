package com.zoffl.mybot.stateful.schedule

import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.stateful.chat.ScheduledRun
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll

data class ScheduleState(
    val tasks: Map<String, ScheduledTask> = emptyMap(),
    val runs: Map<String, List<ScheduledRun>> = emptyMap(),
    val error: String? = null,
    val alarmsRestored: Boolean = false,
)

private data class RunIdentity(val taskId: String, val generation: String, val runId: String)

private val ScheduledTask.runningIdentity: RunIdentity?
    get() = lastRun?.takeIf { it.status == "running" }?.let { RunIdentity(id, generation, it.id) }

private fun ScheduledTask.finishRun(run: TaskRun, status: String, now: Instant, output: String?, error: String?): ScheduledTask = copy(
    status = if (nextRunAt != null) "scheduled" else status,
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
) {
    private val jobs = mutableMapOf<RunIdentity, Job>()
    private val mutableState = MutableStateFlow(ScheduleState())
    val state: StateFlow<ScheduleState> = mutableState.asStateFlow()

    init {
        when (val loaded = store.load()) {
            is Result.Failure -> mutableState.value = ScheduleState(error = loaded.error)
            is Result.Success -> {
                val recovered = loaded.value.associate { task ->
                    val run = task.lastRun
                    task.id to if (run?.status == "running") task.copy(
                        status = if (task.nextRunAt == null) "interrupted" else "scheduled",
                        lastRun = run.copy(
                            status = "interrupted",
                            finishedAt = alarms.currentTime().toString(),
                            error = "The app process stopped during this run. The action will not be replayed.",
                        ),
                    ) else task
                }
                save(recovered).handleFailure { mutableState.value = ScheduleState(error = it) }
            }
        }
    }

    @Synchronized
    fun tasks(): Result<List<ScheduledTask>, String> = readyTasks().map { it.values.toList() }

    @Synchronized
    fun add(
        requestId: String,
        name: String?,
        schedule: TaskSchedule,
        action: TaskAction,
        cwd: String,
        timeoutSeconds: Long,
        nextRunAt: Instant,
    ): Result<ScheduledTask, String> {
        val current = readyTasks().getOrElse { return Result.Failure(it) }
        current.values.firstOrNull { it.requestId == requestId }?.let { return Result.Success(it) }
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
        save(current + (task.id to task)).getOrElse { return Result.Failure(it) }
        arm(task).getOrElse { error ->
            save(mutableState.value.tasks - task.id).getOrElse { return Result.Failure(it) }
            return Result.Failure(error)
        }
        return Result.Success(task)
    }

    @Synchronized
    fun cancel(id: String): Result<Unit, String> = revoke(id, delete = false)

    @Synchronized
    fun delete(id: String): Result<Unit, String> = revoke(id, delete = true)

    @Synchronized
    fun resume(): Result<Unit, String> {
        if (!mutableState.value.alarmsRestored) return restore()
        val current = readyTasks().getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not resume scheduled tasks." }) {
            if (alarms.canSchedule()) {
                for (task in current.values) {
                    if (task.status != "cancelled" && task.nextRunAt != null) arm(task).getOrElse { return Result.Failure(it) }
                }
            }
        }
    }

    @Synchronized
    fun restore(): Result<Unit, String> {
        val current = readyTasks().getOrElse { return Result.Failure(it) }
        mutableState.value = mutableState.value.copy(alarmsRestored = false)
        return captureResult({ it.message ?: "Could not restore scheduled tasks." }) {
            val now = alarms.currentTime()
            val restored = current.toMutableMap()
            for ((id, original) in current) {
                if (original.status == "cancelled" || original.nextRunAt == null) continue
                val task = if (original.schedule is TaskSchedule.Cron) {
                    original.copy(nextRunAt = nextOccurrence(original.schedule, now).getOrElse { return Result.Failure(it) })
                } else original
                restored[id] = task
                if (alarms.canSchedule()) arm(task).getOrElse { return Result.Failure(it) }
            }
            save(restored, alarmsRestored = true).getOrElse { return Result.Failure(it) }
        }
    }

    suspend fun deleteForDirectory(cwd: String): Result<Unit, String> {
        val directory = canonicalScheduleDirectory(cwd)
        val running = synchronized(this) {
            val current = readyTasks().getOrElse { return Result.Failure(it) }
            val matching = current.values.filter {
                val path = canonicalScheduleDirectory(it.cwd)
                path == directory || path.startsWith("$directory/")
            }
            val matchingIds = matching.map { it.id }.toSet()
            val active = jobs.filterKeys { it.taskId in matchingIds }.values.toList()
            for (task in matching) revoke(task.id, delete = true).getOrElse { return Result.Failure(it) }
            active
        }
        running.joinAll()
        return Result.Success(Unit)
    }

    @Synchronized
    fun claim(id: String, generation: String, due: String, job: Job): Result<ScheduledTask?, String> {
        val current = readyTasks().getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not claim the scheduled task." }) {
            val task = current[id] ?: return Result.Success(null)
            if (task.status == "cancelled" || task.generation != generation || task.nextRunAt != due) return Result.Success(null)
            val now = alarms.currentTime()
            if (Instant.parse(due) > now) {
                arm(task).getOrElse { return Result.Failure(it) }
                return Result.Success(null)
            }
            val next = (task.schedule as? TaskSchedule.Cron)?.let { nextOccurrence(it, now).getOrElse { return Result.Failure(it) } }
            if (task.runningIdentity != null) {
                val advanced = task.copy(nextRunAt = next)
                save(current + (id to advanced)).getOrElse { failure -> return Result.Failure(failure) }
                arm(advanced).getOrElse { return Result.Failure(it) }
                return Result.Success(null)
            }
            val run = TaskRun(UUID.randomUUID().toString(), due, now.toString())
            val claimed = task.copy(status = "running", nextRunAt = next, priorRuns = task.priorRuns + listOfNotNull(task.lastRun), lastRun = run)
            save(current + (id to claimed)).getOrElse { return Result.Failure(it) }
            arm(claimed).getOrElse { error ->
                finish(claimed, "failed", error = error).getOrElse { return Result.Failure(it) }
                return Result.Failure(error)
            }
            jobs[RunIdentity(id, generation, run.id)] = job
            claimed
        }
    }

    @Synchronized
    fun finish(task: ScheduledTask, status: String, output: String? = null, error: String? = null): Result<Unit, String> {
        val current = readyTasks().getOrElse { return Result.Failure(it) }
        val identity = task.runningIdentity ?: return Result.Success(Unit)
        try {
            val active = current[identity.taskId]?.takeIf { it.runningIdentity == identity } ?: return Result.Success(Unit)
            val run = active.lastRun ?: return Result.Success(Unit)
            val finished = active.finishRun(run, status, alarms.currentTime(), output, error)
            return save(current + (active.id to finished))
        } finally {
            jobs.remove(identity)
        }
    }

    @Synchronized
    fun requireActive(task: ScheduledTask): ScheduledTask {
        val identity = task.runningIdentity ?: throw CancellationException("The task was cancelled.")
        return mutableState.value.tasks[identity.taskId]?.takeIf { it.runningIdentity == identity }
            ?: throw CancellationException("The task was cancelled.")
    }

    @Synchronized
    fun recordConversation(task: ScheduledTask, sessionId: String): Result<Unit, String> {
        val current = requireActive(task)
        val run = current.lastRun ?: return Result.Failure("The scheduled run is unavailable.")
        return save(mutableState.value.tasks + (task.id to current.copy(lastRun = run.copy(sessionId = sessionId))))
    }

    private fun revoke(id: String, delete: Boolean): Result<Unit, String> {
        val current = readyTasks().getOrElse { return Result.Failure(it) }
        current[id]?.let { task ->
            val cancelled = task.copy(
                status = "cancelled",
                nextRunAt = null,
                generation = UUID.randomUUID().toString(),
                lastRun = task.lastRun?.let {
                    if (it.status == "running") it.copy(status = "cancelled", finishedAt = alarms.currentTime().toString()) else it
                },
            )
            save(current + (id to cancelled)).getOrElse { return Result.Failure(it) }
            task.runningIdentity?.let { jobs[it]?.cancel() }
            alarms.cancel(task).getOrElse { return Result.Failure(it) }
            if (delete) save(mutableState.value.tasks - id).getOrElse { return Result.Failure(it) }
        }
        return Result.Success(Unit)
    }

    private fun readyTasks(): Result<Map<String, ScheduledTask>, String> {
        mutableState.value.error?.let { return Result.Failure(it) }
        return Result.Success(mutableState.value.tasks)
    }

    private fun arm(task: ScheduledTask): Result<Unit, String> =
        if (task.nextRunAt == null) alarms.cancel(task) else alarms.arm(task, alarms.currentTime())

    private fun save(next: Map<String, ScheduledTask>, alarmsRestored: Boolean = mutableState.value.alarmsRestored): Result<Unit, String> {
        store.save(next.values.toList()).handleFailure { return Result.Failure(it) }
        val runs = next.values.filter { it.action is TaskAction.Pi }.flatMap { task ->
            (task.priorRuns + listOfNotNull(task.lastRun)).mapNotNull { run ->
                run.sessionId?.let {
                    ScheduledRun(
                        run.id,
                        task.name,
                        task.cwd,
                        it,
                        run.startedAt,
                        run.status,
                        Instant.parse(run.startedAt).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                        run.error,
                    )
                }
            }
        }.sortedWith(compareByDescending<ScheduledRun> { it.startedAt }.thenByDescending { it.id }).groupBy { it.cwd }
        mutableState.value = ScheduleState(tasks = next, runs = runs, alarmsRestored = alarmsRestored)
        return Result.Success(Unit)
    }

    private fun nextOccurrence(cron: TaskSchedule.Cron, now: Instant): Result<String, String> {
        val parsed = CronExpression.create(cron.cron).getOrElse { return Result.Failure(it) }
        val zone = captureResult({ it.message ?: "Invalid cron timezone." }) { ZoneId.of(cron.timezone) }.getOrElse { return Result.Failure(it) }
        return parsed.next(now, zone).map(Instant::toString)
    }
}
