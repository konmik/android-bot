package com.zoffl.mybot.stateful.schedule

import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.util.writeAtomically
import com.zoffl.mybot.util.handleFailure
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.AtomicFile
import com.zoffl.mybot.stateful.chat.ScheduledRun
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.primitive
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms

data class ScheduleState(val runs: Map<String, List<ScheduledRun>> = emptyMap())

private data class RunIdentity(val taskId: String, val generation: String, val runId: String)

private val ScheduledTask.runningIdentity: RunIdentity?
    get() = lastRun?.takeIf { it.status == "running" }?.let { RunIdentity(id, generation, it.id) }

private fun ScheduledTask.finishRun(run: TaskRun, status: String, now: Instant, output: String?, error: String?): ScheduledTask = copy(
    status = if (nextRunAt != null) "scheduled" else status,
    lastRun = run.copy(status = status, finishedAt = now.toString(),
        output = output?.takeLast(16384), error = error?.takeLast(4096)),
)

class ScheduleTasks(
    private val app: Application,
    private val launcher: LinuxProcesses,
    private val alarms: AndroidScheduleAlarms,
    private val deviceControl: AndroidDeviceControl,
    private val ioDispatcher: CoroutineDispatcher,
    private val projects: ProjectChats,
    private val conversations: ProjectSessionRegistry,
    private val projectLock: ProjectLock,
) {
    private val file = AtomicFile(File(app.filesDir, "scheduled-tasks.json"))
    private val loaded = captureResult({ it.message ?: "Could not read scheduled tasks." }) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) file.openRead().use {
            appJson.decodeFromString<List<ScheduledTask>>(it.readBytes().toString(Charsets.UTF_8)).associateByTo(linkedMapOf()) { task -> task.id }
        } else linkedMapOf()
    }
    private val tasks: MutableMap<String, ScheduledTask> = when (loaded) {
        is Result.Success -> loaded.value
        is Result.Failure -> linkedMapOf()
    }
    private val jobs = mutableMapOf<RunIdentity, Job>()
    private val mutableState = MutableStateFlow(ScheduleState())
    val state = mutableState.asStateFlow()
    private val initialized: Result<Unit, String>
    private var alarmsRestored = false

    init {
        initialized = when (loaded) {
            is Result.Failure -> loaded
            is Result.Success -> {
                val recovered = tasks.mapValues { (_, task) ->
                    val run = task.lastRun
                    if (run?.status == "running") task.copy(status = if (task.nextRunAt == null) "interrupted" else "scheduled", lastRun = run.copy(
                        status = "interrupted", finishedAt = alarms.currentTime().toString(), error = "The app process stopped during this run. The action will not be replayed.",
                    )) else task
                }
                save(recovered)
            }
        }
    }

    @Synchronized
    fun command(requestId: String, args: JsonObject): Result<JsonObject, DeviceError> {
        initialized.getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        return captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid schedule arguments.") }) {
            when (args.text("operation").getOrElse { return Result.Failure(it) }) {
                "status" -> access()
                "list" -> buildJsonObject {
                    put("tasks", appJson.encodeToJsonElement(tasks.values.map(::ScheduledTaskDescription)))
                    put("exactAlarmsAllowed", alarms.canSchedule())
                }
                "add" -> {
                    tasks.values.firstOrNull { it.requestId == requestId }?.let { return Result.Success(buildJsonObject { put("task", appJson.encodeToJsonElement(ScheduledTaskDescription(it))) }) }
                    if (!alarms.canSchedule()) return Result.Failure(DeviceError("permission_required", "Enable Alarms & reminders for ${BuildConfig.APP_NAME} before scheduling tasks.", access()))
                    val rawCwd = args.text("cwd").getOrElse { return Result.Failure(it) } ?: return invalid("cwd is required.")
                    if (rawCwd.length > 4096 || !rawCwd.startsWith('/') || '\\' in rawCwd || rawCwd.split('/').any { it == ".." || it == "." }) return invalid("cwd must be an absolute Linux path without dot segments.")
                    val cwd = canonicalDirectory(rawCwd)
                    if (!conversations.acceptsDirectory(cwd)) return invalid("The project is unavailable.")
                    if (listOf("/workspace", "/projects", "/root", "/tmp").none { cwd == it || cwd.startsWith("$it/") }) return invalid("cwd must be inside /workspace, /projects, /root or /tmp.")
                    val at = args.text("at").getOrElse { return Result.Failure(it) }
                    val cron = args.text("cron").getOrElse { return Result.Failure(it) }
                    if ((at == null) == (cron == null)) return invalid("Choose exactly one of at or cron.")
                    val now = alarms.currentTime()
                    val schedule: TaskSchedule
                    val next: Instant
                    if (at != null) {
                        val time = OffsetDateTime.parse(at).toInstant()
                        if (time <= now) return invalid("at must be a future timestamp with an offset.")
                        schedule = TaskSchedule.At(time.toString()); next = time
                    } else {
                        val zone = ZoneId.of(args.text("timezone").getOrElse { return Result.Failure(it) } ?: ZoneId.systemDefault().id)
                        val expression = cron!!
                        if (expression.length > 256) return invalid("Cron is too long.")
                        next = CronExpression.create(expression).getOrElse { return invalid(it) }.next(now, zone).getOrElse { return invalid(it) }
                        schedule = TaskSchedule.Cron(expression, zone.id)
                    }
                    val rawAction = args["action"] as? JsonObject ?: return invalid("action is required.")
                    val action = appJson.decodeFromJsonElement<TaskAction>(rawAction)
                    when (action) {
                        is TaskAction.Pi -> if (action.prompt.isBlank() || action.prompt.length > 32768) return invalid("Invalid ${BuildConfig.APP_NAME} prompt.")
                        is TaskAction.Shell -> if (action.command.isBlank() || action.command.length > 32768) return invalid("Invalid shell command.")
                        is TaskAction.AndroidIntent -> validateScheduledIntent(action.intent).getOrElse { return Result.Failure(it) }
                    }
                    val timeout = args.primitive("timeoutSeconds")?.long ?: 300
                    if (timeout !in 1..3600) return invalid("timeoutSeconds must be between 1 and 3600.")
                    val name = args.text("name").getOrElse { return Result.Failure(it) }
                    if (name != null && name.length > 256) return invalid("Task name is too long.")
                    val task = ScheduledTask(UUID.randomUUID().toString(), name, schedule, action, cwd, timeout, UUID.randomUUID().toString(), requestId, nextRunAt = next.toString())
                    save(tasks + (task.id to task)).getOrElse { return invalid(it) }
                    arm(task).getOrElse { error ->
                        save(tasks - task.id).getOrElse { return invalid(it) }
                        return invalid(error)
                    }
                    buildJsonObject { put("task", appJson.encodeToJsonElement(ScheduledTaskDescription(task))) }
                }
                "cancel", "delete" -> {
                    val reference = args.text("id").getOrElse { return Result.Failure(it) } ?: return invalid("id is required.")
                    val id = TaskReference.decode(reference) ?: return invalid("id must be a canonical task reference.")
                    val deleted = args.text("operation").getOrElse { return Result.Failure(it) } == "delete"
                    tasks[id]?.let { task ->
                        val cancelled = task.copy(status = "cancelled", nextRunAt = null, generation = UUID.randomUUID().toString(), lastRun = task.lastRun?.let {
                            if (it.status == "running") it.copy(status = "cancelled", finishedAt = alarms.currentTime().toString()) else it
                        })
                        save(tasks + (id to cancelled)).getOrElse { return invalid(it) }
                        task.runningIdentity?.let { jobs[it]?.cancel() }
                        alarms.cancel(task).getOrElse { return invalid(it) }
                        if (deleted) save(tasks - id).getOrElse { return invalid(it) }
                    }
                    buildJsonObject { put(if (deleted) "deleted" else "cancelled", true); put("id", reference) }
                }
                else -> return invalid("Unknown schedule operation.")
            }
        }
    }

    @Synchronized
    fun resume(): Result<Unit, String> {
        if (!alarmsRestored) return restore()
        return captureResult({ it.message ?: "Could not resume scheduled tasks." }) {
            if (alarms.canSchedule()) {
                for (task in tasks.values) {
                    if (task.status != "cancelled" && task.nextRunAt != null) arm(task).getOrElse { return Result.Failure(it) }
                }
            }
        }
    }

    @Synchronized
    fun restore(): Result<Unit, String> {
        initialized.getOrElse { return Result.Failure(it) }
        alarmsRestored = false
        return captureResult({ it.message ?: "Could not restore scheduled tasks." }) {
            val now = alarms.currentTime()
            val restored = tasks.toMutableMap()
            for ((id, original) in tasks) {
                if (original.status == "cancelled" || original.nextRunAt == null) continue
                val task = if (original.schedule is TaskSchedule.Cron) original.copy(nextRunAt = nextOccurrence(original.schedule, now).getOrElse { return Result.Failure(it) }) else original
                restored[id] = task
                if (alarms.canSchedule()) arm(task).getOrElse { return Result.Failure(it) }
            }
            save(restored).getOrElse { return Result.Failure(it) }
            alarmsRestored = true
        }
    }

    suspend fun deleteForDirectory(cwd: String): Result<Unit, String> {
        initialized.getOrElse { return Result.Failure(it) }
        val directory = canonicalDirectory(cwd)
        val running = synchronized(this) {
            val matching = tasks.values.filter { val path = canonicalDirectory(it.cwd); path == directory || path.startsWith("$directory/") }
            val matchingIds = matching.map { it.id }.toSet()
            val active = jobs.filterKeys { it.taskId in matchingIds }.values.toList()
            for (task in matching) command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "delete"); put("id", TaskReference.encode(task.id)) }).map {}.getOrElse { return Result.Failure(it.message) }
            active
        }
        running.joinAll()
        return Result.Success(Unit)
    }

    @Synchronized
    fun claim(id: String, generation: String, due: String, job: Job): Result<ScheduledTask?, String> {
        initialized.getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not claim the scheduled task." }) {
            val task = tasks[id] ?: return Result.Success(null)
            if (task.status == "cancelled" || task.generation != generation || task.nextRunAt != due) return Result.Success(null)
            val now = alarms.currentTime()
            if (Instant.parse(due) > now) { arm(task).getOrElse { return Result.Failure(it) }; return Result.Success(null) }
            val next = (task.schedule as? TaskSchedule.Cron)?.let { nextOccurrence(it, now).getOrElse { return Result.Failure(it) } }
            if (task.runningIdentity != null) {
                val advanced = task.copy(nextRunAt = next)
                save(tasks + (id to advanced)).getOrElse { failure -> return Result.Failure(failure) }
                arm(advanced).getOrElse { return Result.Failure(it) }
                return Result.Success(null)
            }
            val run = TaskRun(UUID.randomUUID().toString(), due, now.toString())
            val claimed = task.copy(status = "running", nextRunAt = next, priorRuns = task.priorRuns + listOfNotNull(task.lastRun), lastRun = run)
            save(tasks + (id to claimed)).getOrElse { return Result.Failure(it) }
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
        initialized.getOrElse { return Result.Failure(it) }
        val identity = task.runningIdentity ?: return Result.Success(Unit)
        try {
            val current = tasks[identity.taskId]?.takeIf { it.runningIdentity == identity } ?: return Result.Success(Unit)
            val run = current.lastRun ?: return Result.Success(Unit)
            val finished = current.finishRun(run, status, alarms.currentTime(), output, error)
            return save(tasks + (current.id to finished))
        } finally { jobs.remove(identity) }
    }

    suspend fun execute(task: ScheduledTask): Result<Pair<String, String?>, String> {
        return when (val action = task.action) {
        is TaskAction.Pi -> {
            currentCoroutineContext().ensureActive()
            val location = projects.forDirectory(canonicalDirectory(task.cwd)).getOrElse { return Result.Failure(it) }
            recordConversation(task, location.id).getOrElse { return Result.Failure(it) }
            conversations.activate().getOrElse { return Result.Failure(it) }
            val conversation = conversations.resolve(location).getOrElse { return Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            requireActive(task).getOrElse { return Result.Failure(it) }
            val run = task.lastRun ?: return Result.Failure("The scheduled run is unavailable.")
            val output = conversation.runScheduled(run.id, action.prompt).getOrElse { return Result.Failure(it) }
            Result.Success("completed" to output?.takeLast(16384))
        }
        is TaskAction.Shell -> {
            val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
            try {
                shell(task, action.command)
            } finally {
                projectLock.releaseProjectChange(reservation)
            }
        }
        is TaskAction.AndroidIntent -> {
            validateScheduledIntent(action.intent).getOrElse { return Result.Failure(it.message) }
            currentCoroutineContext().ensureActive()
            requireActive(task).getOrElse { return Result.Failure(it) }
            deviceControl.scheduledIntent(action.intent).getOrElse { return Result.Failure(it.message) }
            Result.Success("dispatched" to null)
        }
    }

    }

    @Synchronized
    private fun requireActive(task: ScheduledTask): Result<ScheduledTask, String> {
        val identity = task.runningIdentity ?: throw CancellationException("The task was cancelled.")
        val current = tasks[identity.taskId]?.takeIf { it.runningIdentity == identity } ?: throw CancellationException("The task was cancelled.")
        return Result.Success(current)
    }

    @Synchronized
    private fun recordConversation(task: ScheduledTask, sessionId: String): Result<Unit, String> {
        val current = requireActive(task).getOrElse { return Result.Failure(it) }
        val run = current.lastRun ?: return Result.Failure("The scheduled run is unavailable.")
        return save(tasks + (task.id to current.copy(lastRun = run.copy(sessionId = sessionId))))
    }

    @Synchronized
    private fun startShell(task: ScheduledTask, process: LinuxProcessId): Result<Unit, String> {
        requireActive(task).getOrElse { return Result.Failure(it) }
        return launcher.start(process, closeInput = true)
    }

    private suspend fun shell(task: ScheduledTask, command: String): Result<Pair<String, String?>, String> = withContext(ioDispatcher) {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly, task.cwd)
        try {
            val process = launcher.prepareShell(task.cwd, command, owner, DisplayPolicy.VirtualOnly).getOrElse { return@withContext Result.Failure(it) }
            val cleanup: Result<Unit, String>
            val result = try {
                currentCoroutineContext().ensureActive()
                startShell(task, process).flatMap { launcher.collect(process, 16384) }.flatMap { output ->
                    val text = output.output + output.errors
                    if (output.exitCode == 0) Result.Success("completed" to text.takeLast(16384))
                    else Result.Failure("Shell exited with ${output.exitCode}.\n${text.takeLast(4096)}")
                }
            } finally {
                cleanup = launcher.release(process)
            }
            result.flatMap { value -> cleanup.map { value } }
        } finally {
            withContext(NonCancellable) { deviceControl.unregister(owner).join() }
        }
    }

    private fun access() = buildJsonObject {
        put("exactAlarmsAllowed", alarms.canSchedule())
        put("notificationsAllowed", app.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
        put("settingsIntent", buildJsonObject { put("action", Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM); put("data", "package:${app.packageName}") })
    }

    private fun arm(task: ScheduledTask): Result<Unit, String> = if (task.nextRunAt == null) alarms.cancel(task) else alarms.arm(task, alarms.currentTime())

    private fun save(next: Map<String, ScheduledTask>): Result<Unit, String> {
        file.writeAtomically({ it.message ?: "Could not save scheduled tasks." }) { output ->
            output.write(appJson.encodeToString(next.values.toList()).toByteArray())
        }.handleFailure { return Result.Failure(it) }
        tasks.clear(); tasks.putAll(next)
        mutableState.value = ScheduleState(tasks.values.filter { it.action is TaskAction.Pi }.flatMap { task ->
            (task.priorRuns + listOfNotNull(task.lastRun)).mapNotNull { run ->
                run.sessionId?.let { ScheduledRun(run.id, task.name, task.cwd, it, run.startedAt, run.status,
                    Instant.parse(run.startedAt).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")), run.error) }
            }
        }.sortedWith(compareByDescending<ScheduledRun> { it.startedAt }.thenByDescending { it.id }).groupBy { it.cwd })
        return Result.Success(Unit)
    }

    private fun nextOccurrence(cron: TaskSchedule.Cron, now: Instant): Result<String, String> {
        val parsed = CronExpression.create(cron.cron).getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Invalid cron timezone." }) { ZoneId.of(cron.timezone) }.let { zone ->
            val next = parsed.next(now, zone.getOrElse { return Result.Failure(it) }).getOrElse { return Result.Failure(it) }
            Result.Success(next.toString())
        }
    }

    companion object {
        private fun canonicalDirectory(cwd: String) = "/" + cwd.split('/').filter(String::isNotEmpty).joinToString("/")
        private fun invalid(message: String): Result.Failure<DeviceError> = Result.Failure(DeviceError("invalid_arguments", message))

        private fun JsonObject.text(name: String): Result<String?, DeviceError> {
            val value = this[name] ?: return Result.Success(null)
            if (value !is JsonPrimitive || !value.isString) return invalid("$name must be a string.")
            return Result.Success(value.content)
        }

        private fun validateScheduledIntent(spec: JsonObject): Result<Unit, DeviceError> {
            parseIntent(spec).map {}.getOrElse { return Result.Failure(it) }
            if ((spec.text("mode").getOrElse { return Result.Failure(it) } ?: "activity") != "activity") return Result.Failure(DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display."))
            return DeviceActions.validate(DisplayPolicy.VirtualOnly, "intent", spec).map { }
        }

        fun parseIntent(spec: JsonObject): Result<Intent, DeviceError> {
            return captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid intent arguments.") }) {
                val mode = spec.text("mode").getOrElse { return Result.Failure(it) } ?: "activity"
                if (mode !in setOf("activity", "broadcast", "service")) return invalid("Invalid intent mode.")
                val uri = spec.text("uri").getOrElse { return Result.Failure(it) }
                if (uri != null) return@captureResult Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
                val intent = Intent()
                intent.action = spec.text("action").getOrElse { return Result.Failure(it) } ?: Intent.ACTION_VIEW
                val data = spec.text("data").getOrElse { return Result.Failure(it) }?.let(Uri::parse)
                val type = spec.text("type").getOrElse { return Result.Failure(it) }
                if (type == null) intent.data = data else intent.setDataAndType(data, type)
                spec.text("package").getOrElse { return Result.Failure(it) }?.let { intent.setPackage(it) }
                spec.text("component").getOrElse { return Result.Failure(it) }?.let {
                    intent.component = ComponentName.unflattenFromString(it) ?: return invalid("Invalid intent component.")
                }
                spec["categories"]?.let { categories -> categories.jsonArray.forEach { intent.addCategory(it.jsonPrimitive.content) } }
                spec["extras"]?.let { extras ->
                    extras.jsonObject.forEach { (key, value) ->
                        val primitive = value as? JsonPrimitive ?: return invalid("Intent extras must be primitive values.")
                        when {
                            primitive == JsonNull -> intent.putExtra(key, null as String?)
                            primitive.isString -> intent.putExtra(key, primitive.content)
                            primitive.booleanOrNull != null -> intent.putExtra(key, primitive.boolean)
                            primitive.intOrNull != null -> intent.putExtra(key, primitive.int)
                            primitive.longOrNull != null -> intent.putExtra(key, primitive.long)
                            primitive.doubleOrNull != null -> intent.putExtra(key, primitive.double)
                            else -> return invalid("Invalid intent extra.")
                        }
                    }
                }
                intent
            }
        }
    }
}
