package com.zoffl.mybot.schedule

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.AtomicFile
import com.zoffl.mybot.chat.ScheduledRun
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.runtime.AgentEnvironment
import com.zoffl.mybot.runtime.stopAgentProcess
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

fun interface PromptDispatch {
    operator fun invoke(sessionId: String, send: () -> Boolean): Boolean
}

internal fun interface ScheduledPromptRunner {
    suspend operator fun invoke(cwd: String, prompt: String, dispatch: PromptDispatch): String?
}

class ScheduleTasks internal constructor(
    private val app: Application,
    private val runPi: ScheduledPromptRunner,
) {
    private constructor(app: Application) : this(app, { cwd, prompt, dispatch ->
        ProjectSessions.get(app).run(cwd, prompt, dispatch)
    })
    private val file = AtomicFile(File(app.filesDir, "scheduled-tasks.json"))
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val tasks = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) file.openRead().use {
        appJson.decodeFromString<List<ScheduledTask>>(it.readBytes().toString(Charsets.UTF_8)).associateByTo(linkedMapOf()) { task -> task.id }
    } else linkedMapOf()
    private val jobs = mutableMapOf<String, Job>()
    private val mutableRuns = MutableStateFlow<Map<String, List<ScheduledRun>>>(emptyMap())
    val runs = mutableRuns.asStateFlow()

    init {
        synchronized(this) {
            for ((id, task) in tasks.toMap()) {
                if (task.lastRun?.status == "running") {
                    tasks[id] = task.copy(status = if (task.nextRunAt == null) "interrupted" else "scheduled", lastRun = task.lastRun.copy(
                        status = "interrupted", finishedAt = Instant.now().toString(), error = "The app process stopped during this run. The action will not be replayed.",
                    ))
                }
            }
            save()
        }
    }

    @Synchronized
    fun command(requestId: String, args: JsonObject): JsonObject = try {
        when (args.text("operation")) {
            "status" -> access()
            "list" -> buildJsonObject {
                put("tasks", appJson.encodeToJsonElement(tasks.values.toList()))
                put("exactAlarmsAllowed", alarms.canScheduleExactAlarms())
            }
            "add" -> {
                tasks.values.firstOrNull { it.requestId == requestId }?.let { return buildJsonObject { put("task", appJson.encodeToJsonElement(it)) } }
                if (!alarms.canScheduleExactAlarms()) throw DeviceFailure("permission_required", "Enable Alarms & reminders for MyBot before scheduling tasks.", access())
                val rawCwd = args.text("cwd") ?: throw IllegalArgumentException("cwd is required.")
                require(rawCwd.length <= 4096 && rawCwd.startsWith('/') && '\\' !in rawCwd && rawCwd.split('/').none { it == ".." || it == "." }) { "cwd must be an absolute Linux path without dot segments." }
                val cwd = canonicalDirectory(rawCwd)
                require(cwd == "/workspace" || cwd.startsWith("/workspace/") || cwd == "/projects" || cwd.startsWith("/projects/") || cwd == "/root" || cwd.startsWith("/root/") || cwd == "/tmp" || cwd.startsWith("/tmp/")) { "cwd must be inside /workspace, /projects, /root or /tmp." }
                val at = args.text("at")
                val cron = args.text("cron")
                require((at == null) != (cron == null)) { "Choose exactly one of at or cron." }
                val now = Instant.now()
                val schedule: TaskSchedule
                val next: Instant
                if (at != null) {
                    val time = OffsetDateTime.parse(at).toInstant()
                    require(time > now) { "at must be a future timestamp with an offset." }
                    schedule = TaskSchedule.At(time.toString())
                    next = time
                } else {
                    val zone = ZoneId.of(args.text("timezone") ?: ZoneId.systemDefault().id)
                    val expression = requireNotNull(cron)
                    require(expression.length <= 256) { "Cron is too long." }
                    next = CronExpression(expression).next(now, zone)
                    schedule = TaskSchedule.Cron(expression, zone.id)
                }
                val rawAction = args["action"]?.jsonObject ?: throw IllegalArgumentException("action is required.")
                val action = appJson.decodeFromJsonElement<TaskAction>(rawAction)
                when (action) {
                    is TaskAction.Pi -> require(action.prompt.isNotBlank() && action.prompt.length <= 32768) { "Invalid Pi prompt." }
                    is TaskAction.Shell -> require(action.command.isNotBlank() && action.command.length <= 32768) { "Invalid shell command." }
                    is TaskAction.AndroidIntent -> validateScheduledIntent(action.intent)
                }
                val timeout = args["timeoutSeconds"]?.jsonPrimitive?.long ?: 300
                require(timeout in 1..3600) { "timeoutSeconds must be between 1 and 3600." }
                val name = args.text("name")
                require(name == null || name.length <= 256) { "Task name is too long." }
                val task = ScheduledTask(UUID.randomUUID().toString(), name, schedule, action, cwd, timeout, UUID.randomUUID().toString(), requestId, nextRunAt = next.toString())
                tasks[task.id] = task
                save()
                try { arm(task) } catch (error: Exception) {
                    tasks.remove(task.id)
                    save()
                    throw error
                }
                buildJsonObject { put("task", appJson.encodeToJsonElement(task)) }
            }
            "cancel", "delete" -> {
                val id = args.text("id") ?: throw IllegalArgumentException("id is required.")
                val deleted = args.text("operation") == "delete"
                tasks[id]?.let { task ->
                    tasks[id] = task.copy(status = "cancelled", nextRunAt = null, generation = UUID.randomUUID().toString(), lastRun = task.lastRun?.let {
                        if (it.status == "running") it.copy(status = "cancelled", finishedAt = Instant.now().toString()) else it
                    })
                    save()
                    cancelAlarm(task)
                    jobs[id]?.cancel()
                    if (deleted) { tasks.remove(id); save() }
                }
                buildJsonObject { put(if (deleted) "deleted" else "cancelled", true); put("id", id) }
            }
            else -> throw IllegalArgumentException("Unknown schedule operation.")
        }
    } catch (error: DeviceFailure) { throw error } catch (error: Exception) {
        throw DeviceFailure("invalid_arguments", error.message ?: "Invalid schedule arguments.")
    }

    @Synchronized
    fun restore() {
        val now = Instant.now()
        for ((id, original) in tasks.toMap()) {
            var task = original
            if (task.status == "cancelled" || task.nextRunAt == null) continue
            if (task.schedule is TaskSchedule.Cron) {
                val cron = task.schedule
                task = task.copy(nextRunAt = CronExpression(cron.cron).next(now, ZoneId.of(cron.timezone)).toString())
                tasks[id] = task
            }
            if (alarms.canScheduleExactAlarms()) arm(task)
        }
        save()
    }

    suspend fun deleteForDirectory(cwd: String) {
        val directory = canonicalDirectory(cwd)
        val running = synchronized(this) {
            val matching = tasks.values.filter {
                val taskDirectory = canonicalDirectory(it.cwd)
                taskDirectory == directory || taskDirectory.startsWith("$directory/")
            }
            val active = matching.mapNotNull { jobs[it.id] }
            matching.forEach { task ->
                command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "delete"); put("id", task.id) })
            }
            active
        }
        running.forEach { it.join() }
    }

    @Synchronized
    fun claim(id: String, generation: String, due: String, job: Job): ScheduledTask? {
        val task = tasks[id] ?: return null
        if (task.status == "cancelled" || task.generation != generation || task.nextRunAt != due) return null
        if (Instant.parse(due) > Instant.now()) {
            arm(task)
            return null
        }
        val next = (task.schedule as? TaskSchedule.Cron)?.let { CronExpression(it.cron).next(Instant.now(), ZoneId.of(it.timezone)).toString() }
        if (task.lastRun?.status == "running") {
            tasks[id] = task.copy(nextRunAt = next)
            save()
            arm(tasks.getValue(id))
            return null
        }
        val runId = UUID.randomUUID().toString()
        val claimed = task.copy(status = "running", nextRunAt = next, priorRuns = task.priorRuns + listOfNotNull(task.lastRun), lastRun = TaskRun(runId, due, Instant.now().toString()))
        tasks[id] = claimed
        jobs[id] = job
        save()
        arm(claimed)
        return claimed
    }

    @Synchronized
    fun finish(task: ScheduledTask, status: String, output: String? = null, error: String? = null) {
        val current = tasks[task.id]
        if (current?.generation == task.generation && current.lastRun?.id == task.lastRun?.id && current.lastRun?.status == "running") {
            tasks[task.id] = current.copy(status = if (current.nextRunAt != null) "scheduled" else status, lastRun = current.lastRun.copy(
                status = status, finishedAt = Instant.now().toString(), output = output?.takeLast(16384), error = error?.takeLast(4096),
            ))
            save()
        }
        jobs.remove(task.id)
    }

    suspend fun execute(task: ScheduledTask): Pair<String, String?> = when (val action = task.action) {
        is TaskAction.Pi -> {
            val context = currentCoroutineContext()
            val output = runPi(canonicalDirectory(task.cwd), action.prompt) { sessionId, send ->
                context.ensureActive()
                active(task) { current ->
                    tasks[task.id] = current.copy(lastRun = requireNotNull(current.lastRun).copy(sessionId = sessionId))
                    save()
                    send()
                }
            }
            "completed" to output?.takeLast(16384)
        }
        is TaskAction.Shell -> shell(task, action.command)
        is TaskAction.AndroidIntent -> {
            validateScheduledIntent(action.intent)
            DeviceControl.start(app)
            DeviceControl.scheduledIntent(action.intent) { effect(task) {} }
            "dispatched" to null
        }
    }

    private suspend fun <T> effect(task: ScheduledTask, action: () -> T): T {
        currentCoroutineContext().ensureActive()
        return active(task) { action() }
    }

    private fun <T> active(task: ScheduledTask, action: (ScheduledTask) -> T): T = synchronized(this) {
        val current = tasks[task.id]
        if (current?.generation != task.generation || current.lastRun?.id != task.lastRun?.id || current.lastRun?.status != "running") throw CancellationException("The task was cancelled.")
        action(current)
    }

    private suspend fun shell(task: ScheduledTask, command: String): Pair<String, String?> = coroutineScope {
        val owner = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.VirtualOnly)
        var child: Process? = null
        try {
            withContext(NonCancellable) { child = AgentEnvironment(app).openShell(task.cwd, command, owner) }
            val process = requireNotNull(child)
            effect(task) {
                process.outputStream.write("run\n".toByteArray())
                process.outputStream.flush()
                process.outputStream.close()
            }
            val output = async(Dispatchers.IO) { tail(process.inputStream) }
            val errors = async(Dispatchers.IO) { tail(process.errorStream) }
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) delay(25)
            val text = output.await() + errors.await()
            check(process.exitValue() == 0) { "Shell exited with ${process.exitValue()}.\n${text.takeLast(4096)}" }
            "completed" to text.takeLast(16384)
        } finally {
            child?.let(::stopAgentProcess)
            DeviceControl.unregister(owner)
        }
    }

    private fun tail(input: java.io.InputStream): String {
        val text = StringBuilder()
        input.reader().use { reader ->
            val buffer = CharArray(2048)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                text.append(buffer, 0, count)
                if (text.length > 16384) text.delete(0, text.length - 16384)
            }
        }
        return text.toString()
    }

    private fun access() = buildJsonObject {
        put("exactAlarmsAllowed", alarms.canScheduleExactAlarms())
        put("notificationsAllowed", app.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
        put("settingsIntent", buildJsonObject { put("action", Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM); put("data", "package:${app.packageName}") })
    }

    private fun alarmIntent(task: ScheduledTask) = Intent(app, ScheduleReceiver::class.java).setAction("com.zoffl.mybot.SCHEDULE_DUE")
        .setData(Uri.parse("mybot-schedule:${task.id}")).putExtra("id", task.id).putExtra("generation", task.generation).putExtra("due", task.nextRunAt)

    private fun cancelAlarm(task: ScheduledTask) {
        val pending = PendingIntent.getBroadcast(app, 0, alarmIntent(task), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (pending != null) { alarms.cancel(pending); pending.cancel() }
    }

    private fun arm(task: ScheduledTask) {
        if (task.nextRunAt == null) { cancelAlarm(task); return }
        val pending = PendingIntent.getBroadcast(app, 0, alarmIntent(task), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, maxOf(Instant.parse(task.nextRunAt).toEpochMilli(), System.currentTimeMillis() + 100), pending)
    }

    private fun save() {
        val output = file.startWrite()
        try { output.write(appJson.encodeToString(tasks.values.toList()).toByteArray()); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
        mutableRuns.value = tasks.values.filter { it.action is TaskAction.Pi }.flatMap { task ->
            (task.priorRuns + listOfNotNull(task.lastRun)).mapNotNull { run ->
                run.sessionId?.let { ScheduledRun(run.id, task.name, task.cwd, it, run.startedAt, run.status,
                    Instant.parse(run.startedAt).atZone(ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")), run.error) }
            }
        }.sortedWith(compareByDescending<ScheduledRun> { it.startedAt }.thenByDescending { it.id }).groupBy { it.cwd }
    }

    companion object {
        private fun canonicalDirectory(cwd: String) = "/" + cwd.split('/').filter(String::isNotEmpty).joinToString("/")

        @Volatile private var instance: ScheduleTasks? = null
        fun get(context: Context): ScheduleTasks = instance ?: synchronized(this) {
            instance ?: ScheduleTasks(context.applicationContext as Application).also { instance = it }
        }

        private fun JsonObject.text(name: String): String? = this[name]?.let {
            require(it is JsonPrimitive && it.isString) { "$name must be a string." }
            it.content
        }

        private fun validateScheduledIntent(spec: JsonObject) {
            parseIntent(spec)
            if ((spec.text("mode") ?: "activity") != "activity") throw DeviceFailure("policy_denied", "Scheduled intents must launch an activity on a virtual display.")
            com.zoffl.mybot.device.DeviceActions.validate(com.zoffl.mybot.device.DisplayPolicy.VirtualOnly, "intent", spec)
        }

        fun parseIntent(spec: JsonObject): Intent {
            require((spec.text("mode") ?: "activity") in setOf("activity", "broadcast", "service")) { "Invalid intent mode." }
            return spec.text("uri")?.let { Intent.parseUri(it, Intent.URI_INTENT_SCHEME) } ?: Intent().apply {
                action = spec.text("action") ?: Intent.ACTION_VIEW
                val data = spec.text("data")?.let(Uri::parse)
                val type = spec.text("type")
                if (type == null) this.data = data else setDataAndType(data, type)
                spec.text("package")?.let(::setPackage)
                spec.text("component")?.let { component = ComponentName.unflattenFromString(it) ?: throw IllegalArgumentException("Invalid intent component.") }
                spec["categories"]?.jsonArray?.forEach { addCategory(it.jsonPrimitive.content) }
                spec["extras"]?.jsonObject?.forEach { (key, value) ->
                    val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException("Intent extras must be primitive values.")
                    when {
                        primitive == JsonNull -> putExtra(key, null as String?)
                        primitive.isString -> putExtra(key, primitive.content)
                        primitive.booleanOrNull != null -> putExtra(key, primitive.boolean)
                        primitive.intOrNull != null -> putExtra(key, primitive.int)
                        primitive.longOrNull != null -> putExtra(key, primitive.long)
                        primitive.doubleOrNull != null -> putExtra(key, primitive.double)
                        else -> throw IllegalArgumentException("Invalid intent extra.")
                    }
                }
            }
        }
    }
}
