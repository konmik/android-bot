package com.zoffl.mybot.service.schedule

import android.R.drawable.ic_lock_idle_alarm
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.di.MainDispatcher
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.IntentLaunchSpec
import com.zoffl.mybot.gateway.runtime.AgentInstaller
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
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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

class ScheduleReceiver(
    private val schedules: ScheduleTasks,
    private val installer: AgentInstaller,
    private val ioDispatcher: CoroutineDispatcher,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.zoffl.mybot.SCHEDULE_DUE") {
            try {
                context.startForegroundService(
                    Intent().setClassName(context, "com.zoffl.mybot.service.schedule.ScheduleService").putExtras(intent)
                )
            } catch (error: ForegroundServiceStartNotAllowedException) {
                Log.w("ScheduleReceiver", "Could not start schedule service.", error)
            }
            return
        }
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        scope.launch {
            try {
                if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
                    installer.refreshTimezones().handleFailure { Log.w("ScheduleReceiver", it) }
                }
                schedules.restore().handleFailure { Log.w("ScheduleReceiver", it) }
            } finally {
                pending?.finish()
                scope.cancel()
            }
        }
    }
}

private data class ActiveRunKey(val taskId: String, val generation: String, val runId: String)

class ScheduleService(
    private val schedules: ScheduleTasks,
    private val setup: AndroidAdbSetup,
    private val projects: ProjectChats,
    private val launcher: LinuxProcesses,
    private val deviceControl: AndroidDeviceControl,
    private val projectLock: ProjectLock,
    private val wakeLock: ScheduleWakeLock,
    private val mainDispatcher: MainDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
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
            Notification.Builder(this, "schedule").setSmallIcon(ic_lock_idle_alarm)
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
        work = scope.launch(ioDispatcher) {
            try {
                val task = schedules.claim(id, generation, due).getOrElse {
                    Log.w("ScheduleService", it)
                    return@launch
                } ?: return@launch
                val runKey = task.lastRun?.let { ActiveRunKey(task.id, task.generation, it.id) }
                withContext(mainDispatcher) { if (work in running) running[work] = runKey }
                val ticket = wakeLock.acquire((task.timeoutSeconds + 15) * 1000)
                try {
                    val result = withTimeout(task.timeoutSeconds.seconds) { execute(task) }
                    when (result) {
                        is Result.Success -> schedules.finish(task, result.value.first, result.value.second)
                        is Result.Failure -> schedules.finish(task, "failed", error = result.error)
                    }.handleFailure { Log.w("ScheduleService", it) }
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    schedules.finish(task, "failed", error = "The task exceeded its ${task.timeoutSeconds} second timeout.")
                        .handleFailure { Log.w("ScheduleService", it) }
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) {
                        schedules.finish(task, "interrupted", error = "The task was stopped.")
                            .handleFailure { Log.w("ScheduleService", it) }
                    }
                    throw cancelled
                } catch (error: Exception) {
                    schedules.finish(task, "failed", error = error.message ?: "The task failed.")
                        .handleFailure { Log.w("ScheduleService", it) }
                } finally {
                    wakeLock.release(ticket)
                }
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    running.remove(work)
                    stopIfIdle()
                }
            }
        }
        running[work] = null
        return START_NOT_STICKY
    }

    suspend fun execute(task: ScheduledTask): Result<Pair<String, String?>, String> = when (val action = task.action) {
        is TaskAction.Pi -> executePi(task, action.prompt)
        is TaskAction.Shell -> executeShell(task, action.command)
        is TaskAction.AndroidIntent -> executeIntent(task, action.intent)
    }

    private suspend fun executePi(task: ScheduledTask, prompt: String): Result<Pair<String, String?>, String> {
        val active = schedules.requireActive(task).getOrElse { return Result.Failure(it) }
        val session = projects.sessionForScheduled(active.cwd).getOrElse { return Result.Failure(it) }
        val output = session.runScheduledTurn(prompt).getOrElse { return Result.Failure(it) }
        return Result.Success("completed" to output)
    }

    private suspend fun executeShell(task: ScheduledTask, command: String): Result<Pair<String, String?>, String> {
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            withContext(ioDispatcher) {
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
