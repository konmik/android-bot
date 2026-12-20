package com.zoffl.mybot.service.schedule

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.IntentLaunchSpec
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.schedule.ScheduleWakeLock
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.schedule.ScheduleState
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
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

class ScheduleService(
    private val schedules: ScheduleTasks,
    private val setup: AndroidAdbSetup,
    private val projects: ProjectChats,
    private val launcher: LinuxProcesses,
    private val deviceControl: AndroidDeviceControl,
    private val projectLock: ProjectLock,
    private val wakeLock: ScheduleWakeLock,
    private val dispatchers: AppDispatchers,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private var latestStartId = 0
    private val running = mutableMapOf<Job, ActiveRunKey?>()

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("schedule", "Scheduled tasks", NotificationManager.IMPORTANCE_LOW)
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
                .setContentTitle(BuildConfig.APP_NAME).setContentText("Running scheduled tasks").setOngoing(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        latestStartId = startId
        val id = intent?.getStringExtra("id")
        val generation = intent?.getStringExtra("generation")
        val due = intent?.getStringExtra("due")
        if (id == null || generation == null || due == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        lateinit var work: Job
        work = scope.launch(dispatchers.io, start = CoroutineStart.LAZY) {
            try {
                captureResult("Scheduled task failed.") {
                    val task = schedules.claim(id, generation, due).getOrElse {
                        Log.w("ScheduleService", it)
                        return@captureResult
                    } ?: return@captureResult
                    val runKey = task.lastRun?.let { ActiveRunKey(task.id, task.generation, it.id) }
                    val active = withContext(dispatchers.mainImmediate) {
                        if (work in running) running[work] = runKey
                        runKey == null || runKey in activeRunKeys(schedules.state.value)
                    }
                    if (!active) return@captureResult
                    val ticket = wakeLock.acquire((task.timeoutSeconds + 15) * 1000)
                    try {
                        val result = withTimeout(task.timeoutSeconds.seconds) { execute(task) }
                        when (result) {
                            is Result.Success -> schedules.finish(task, result.value.first, result.value.second)
                            is Result.Failure -> schedules.finish(task, "failed", error = result.error)
                        }.handleFailure { Log.w("ScheduleService", it) }
                    } catch (_: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                        captureResult("Could not finish timed-out task.") {
                            schedules.finish(task, "failed", error = "The task exceeded its ${task.timeoutSeconds} second timeout.")
                                .handleFailure { Log.w("ScheduleService", it) }
                        }.handleFailure { Log.w("ScheduleService", it) }
                    } catch (cancelled: CancellationException) {
                        withContext(NonCancellable) {
                            captureResult("Could not mark interrupted task.") {
                                schedules.finish(task, "interrupted", error = "The task was stopped.")
                                    .handleFailure { Log.w("ScheduleService", it) }
                            }.handleFailure { Log.w("ScheduleService", it) }
                        }
                        throw cancelled
                    } catch (error: Exception) {
                        captureResult("Could not record task failure.") {
                            schedules.finish(task, "failed", error = error.message ?: "The task failed.")
                                .handleFailure { Log.w("ScheduleService", it) }
                        }.handleFailure { Log.w("ScheduleService", it) }
                    } finally {
                        captureResult("Could not release wake lock.") { wakeLock.release(ticket) }
                            .handleFailure { Log.w("ScheduleService", it) }
                    }
                }.handleFailure { Log.w("ScheduleService", it) }
            } finally {
                withContext(NonCancellable + dispatchers.mainImmediate) {
                    running.remove(work)
                    stopIfIdle()
                }
            }
        }
        running[work] = null
        work.start()
        return START_NOT_STICKY
    }

    suspend fun execute(task: ScheduledTask): Result<Pair<String, String?>, String> = when (val action = task.action) {
        is TaskAction.Pi -> executePi(task, action.prompt)
        is TaskAction.Shell -> executeShell(task, action.command)
        is TaskAction.AndroidIntent -> executeIntent(task, action.intent)
    }

    private suspend fun executePi(task: ScheduledTask, prompt: String): Result<Pair<String, String?>, String> {
        val active = schedules.requireActive(task).getOrElse { return Result.Failure(it) }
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
