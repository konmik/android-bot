package com.zoffl.android.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.zoffl.android.bot.gateway.device.DeviceActions
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.WakeLockTicket
import com.zoffl.android.bot.service.analytics.AnalyticsTracker
import com.zoffl.android.bot.service.device.DeviceSocketServer
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private data class ActiveRunKey(val taskId: String, val generation: String, val runId: String)

private data class ScheduleTrigger(val id: String, val generation: String, val due: String)

class ScheduleService(
    private val schedules: ScheduleTasks,
    private val setup: AndroidAdbSetup,
    private val virtualScreenSettings: VirtualScreenSettings,
    private val socketServer: DeviceSocketServer,
    private val projects: ProjectChats,
    private val launcher: LinuxProcesses,
    private val deviceControl: AndroidDeviceControl,
    private val projectLock: ProjectLock,
    private val wakeLock: ScheduleWakeLock,
    private val analytics: AnalyticsTracker,
    private val dispatchers: AppDispatchers,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private var latestStartId = 0
    private val running = mutableMapOf<Job, ActiveRunKey?>()

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("schedule", getString(R.string.schedule_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        scope.launch {
            schedules.state.collect { state ->
                val activeKeys = activeRunKeys(state)
                running.entries.toList().forEach { (job, key) ->
                    if (key != null && key !in activeKeys) job.cancel()
                }
            }
        }
    }

    private fun activeRunKeys(state: ScheduleState): Set<ActiveRunKey> = when (state) {
        is ScheduleState.Ready -> state.tasks.values.mapNotNull { task ->
            task.lastRun?.takeIf { it.status == "running" }?.let { ActiveRunKey(task.id, task.generation, it.id) }
        }.toSet()
        else -> emptySet()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            2,
            Notification.Builder(this, "schedule").setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(BuildConfig.APP_NAME).setContentText(getString(R.string.schedule_notification_running)).setOngoing(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        latestStartId = startId
        val trigger = parseScheduleTrigger(intent)
        if (trigger == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        launchScheduledWork(trigger)
        return START_NOT_STICKY
    }

    private fun parseScheduleTrigger(intent: Intent?): ScheduleTrigger? =
        if (intent == null) null else extractScheduleTrigger(intent)

    private fun extractScheduleTrigger(intent: Intent): ScheduleTrigger? {
        val id = intent.getStringExtra("id") ?: return null
        val generation = intent.getStringExtra("generation") ?: return null
        val due = intent.getStringExtra("due") ?: return null
        return ScheduleTrigger(id, generation, due)
    }

    private fun launchScheduledWork(trigger: ScheduleTrigger) {
        lateinit var work: Job
        work = scope.launch(dispatchers.io, start = CoroutineStart.LAZY) {
            runScheduledWork(work, trigger)
        }
        running[work] = null
        work.start()
    }

    private suspend fun runScheduledWork(work: Job, trigger: ScheduleTrigger) {
        try {
            captureResult("Scheduled task failed.") {
                executeTriggeredTask(work, trigger)
            }.handleFailure { Log.w("ScheduleService", it) }
        } finally {
            finishWorkTracking(work)
        }
    }

    private suspend fun finishWorkTracking(work: Job) {
        withContext(NonCancellable + dispatchers.mainImmediate) {
            running.remove(work)
            stopIfIdle()
        }
    }

    private suspend fun executeTriggeredTask(work: Job, trigger: ScheduleTrigger) {
        val task = claimTask(trigger) ?: return
        if (!registerRunningTask(work, task)) return
        runClaimedTask(task)
    }

    private suspend fun claimTask(trigger: ScheduleTrigger): ScheduledTask? =
        schedules.claim(trigger.id, trigger.generation, trigger.due).getOrElse {
            Log.w("ScheduleService", it)
            null
        }

    private suspend fun registerRunningTask(work: Job, task: ScheduledTask): Boolean {
        val runKey = task.lastRun?.let { ActiveRunKey(task.id, task.generation, it.id) }
        return withContext(dispatchers.mainImmediate) {
            if (work in running) running[work] = runKey
            runKey == null || runKey in activeRunKeys(schedules.state.value)
        }
    }

    private suspend fun runClaimedTask(task: ScheduledTask) {
        val ticket = wakeLock.acquire((task.timeoutSeconds + 15) * 1000)
        try {
            val result = withTimeout(task.timeoutSeconds.seconds) { execute(task) }
            recordTaskResult(task, result)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            recordTaskFailure(
                task,
                "Could not finish timed-out task.",
                "failed",
                "The task exceeded its ${task.timeoutSeconds} second timeout.",
            )
        } catch (cancelled: CancellationException) {
            recordInterruptedTask(task)
            throw cancelled
        } catch (error: Exception) {
            recordTaskFailure(
                task,
                "Could not record task failure.",
                "failed",
                error.message ?: "The task failed.",
            )
        } finally {
            releaseWakeLock(ticket)
        }
    }

    private suspend fun recordTaskResult(task: ScheduledTask, result: Result<Pair<String, String?>, String>) = when (result) {
        is Result.Success -> finishAndTrackTask(task, result.value.first, output = result.value.second)
        is Result.Failure -> finishAndTrackTask(task, "failed", error = result.error)
    }

    private suspend fun recordInterruptedTask(task: ScheduledTask) {
        val finished = withContext(NonCancellable) {
            captureResult("Could not mark interrupted task.") {
                finishTask(task, "interrupted", error = "The task was stopped.")
            }
        }
        trackIfFinished(task, "interrupted", finished)
    }

    private suspend fun recordTaskFailure(task: ScheduledTask, logMessage: String, status: String, error: String) {
        val finished = captureResult(logMessage) { finishTask(task, status, error = error) }
        trackIfFinished(task, status, finished)
    }

    private suspend fun finishAndTrackTask(
        task: ScheduledTask,
        status: String,
        output: String? = null,
        error: String? = null,
    ) {
        if (finishTask(task, status, output, error)) {
            analytics.trackScheduledTaskFinished(task.action, status)
        }
    }

    private suspend fun finishTask(
        task: ScheduledTask,
        status: String,
        output: String? = null,
        error: String? = null,
    ): Boolean = when (val finished = schedules.finish(task, status, output, error)) {
        is Result.Success -> finished.value
        is Result.Failure -> {
            Log.w("ScheduleService", finished.error)
            false
        }
    }

    private fun trackIfFinished(task: ScheduledTask, status: String, outcome: Result<Boolean, String>) {
        when (outcome) {
            is Result.Success -> if (outcome.value) analytics.trackScheduledTaskFinished(task.action, status)
            is Result.Failure -> Log.w("ScheduleService", outcome.error)
        }
    }

    private fun releaseWakeLock(ticket: WakeLockTicket) {
        captureResult("Could not release wake lock.") { wakeLock.release(ticket) }
            .handleFailure { Log.w("ScheduleService", it) }
    }

    suspend fun execute(task: ScheduledTask): Result<Pair<String, String?>, String> = when (val action = task.action) {
        is TaskAction.Pi -> executePi(task, action.prompt)
        is TaskAction.Shell -> executeShell(task, action.command)
        is TaskAction.AndroidIntent -> executeIntent(task, action.intent)
    }

    private suspend fun startDeviceSetup() {
        setup.start()
        virtualScreenSettings.ensureLoaded()
    }

    private suspend fun ensureDeviceBridgeReady(): Result<Unit, String> {
        startDeviceSetup()
        return socketServer.start()
    }

    private suspend fun executePi(task: ScheduledTask, prompt: String): Result<Pair<String, String?>, String> {
        val active = schedules.requireActive(task).getOrElse { return Result.Failure(it) }
        ensureDeviceBridgeReady().getOrElse { return Result.Failure(it) }
        val output = projects.runScheduledTurn(active.cwd, prompt).getOrElse { return Result.Failure(it) }
        return Result.Success("completed" to output)
    }

    private suspend fun executeShell(task: ScheduledTask, command: String): Result<Pair<String, String?>, String> {
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            withContext(dispatchers.io) {
                val owner = deviceControl.register(DisplayPolicy.VirtualOnly, task.cwd)
                try {
                    currentCoroutineContext().ensureActive()
                    schedules.requireActive(task).getOrElse { return@withContext Result.Failure(it) }
                    ensureDeviceBridgeReady().getOrElse { return@withContext Result.Failure(it) }
                    val output = launcher.runShell(task.cwd, command, owner, DisplayPolicy.VirtualOnly, 16384)
                        .getOrElse { return@withContext Result.Failure(it) }
                    val text = output.output + output.errors
                    if (output.exitCode == 0) Result.Success("completed" to text.takeLast(16384))
                    else Result.Failure("Shell exited with ${output.exitCode}.\n${text.takeLast(4096)}")
                } finally {
                    withContext(NonCancellable) {
                        captureResult("Could not unregister device control.") { deviceControl.unregister(owner) }
                            .handleFailure { Log.w("ScheduleService", it) }
                    }
                }
            }
        } finally {
            projectLock.releaseProjectChange(reservation)
        }
    }

    private suspend fun executeIntent(task: ScheduledTask, intent: IntentLaunchSpec): Result<Pair<String, String?>, String> {
        DeviceActions.validateIntent(intent).getOrElse { return Result.Failure(it.message) }
        startDeviceSetup()
        setup.awaitConnection().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        schedules.requireActive(task).getOrElse { return Result.Failure(it) }
        deviceControl.scheduledIntent(intent).getOrElse { return Result.Failure(it.message) }
        return Result.Success("dispatched" to null)
    }

    private fun stopIfIdle() {
        if (running.isNotEmpty()) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(latestStartId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
