package com.zoffl.android.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.ScheduleAppEvent
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.crashlytics.CrashSource
import com.zoffl.android.bot.gateway.device.DeviceActions
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.isScheduledRunActive
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private data class ScheduleTrigger(val id: String, val generation: String, val due: String)

private sealed interface ExecutionOutcome {
    data class Finished(val status: String, val output: String?) : ExecutionOutcome
    data class Failed(val error: String, val logMessage: String, val cause: Exception? = null) : ExecutionOutcome
    data object Cancelled : ExecutionOutcome
}

class ScheduleService(
    private val schedules: ScheduleTasks,
    private val setup: AndroidAdbSetup,
    private val virtualScreenSettings: VirtualScreenSettings,
    private val socketGateway: DeviceSocketGateway,
    private val projects: ProjectChats,
    private val launcher: LinuxProcesses,
    private val deviceControl: AndroidDeviceControl,
    private val projectLock: ProjectLock,
    private val wakeLock: ScheduleWakeLock,
    private val dispatchers: AppDispatchers,
    private val analytics: AppAnalytics,
    private val crashReporter: CrashReporter,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private var latestStartId = 0
    private var activeRuns = 0

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("schedule", getString(R.string.schedule_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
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

    private fun parseScheduleTrigger(intent: Intent?): ScheduleTrigger? {
        val id = intent?.getStringExtra("id") ?: return null
        val generation = intent.getStringExtra("generation") ?: return null
        val due = intent.getStringExtra("due") ?: return null
        return ScheduleTrigger(id, generation, due)
    }

    private fun launchScheduledWork(trigger: ScheduleTrigger) {
        activeRuns++
        scope.launch(dispatchers.io) {
            try {
                captureResult("Scheduled task failed.") {
                    val task = schedules.claim(trigger.id, trigger.generation, trigger.due).getOrElse {
                        log { it }
                        return@captureResult
                    } ?: return@captureResult
                    runClaimedTask(task)
                }.handleFailure { log { it } }
            } finally {
                withContext(NonCancellable + dispatchers.mainImmediate) {
                    activeRuns--
                    stopIfIdle()
                }
            }
        }
    }

    private suspend fun runClaimedTask(task: ScheduledTask) {
        val ticket = wakeLock.acquire((task.timeoutSeconds + 15) * 1000)
        try {
            val outcome = try {
                executeWhileActive(task)
            } catch (cancelled: CancellationException) {
                recordInterruptedTask(task)
                throw cancelled
            }
            recordOutcome(task, outcome)
        } finally {
            captureResult("Could not release wake lock.") { wakeLock.release(ticket) }
                .handleFailure { log { it } }
        }
    }

    private suspend fun executeWhileActive(task: ScheduledTask): ExecutionOutcome {
        if (task.lastRun == null) return executeWithTimeout(task)
        return coroutineScope {
            var outcome: ExecutionOutcome = ExecutionOutcome.Cancelled
            val execution = launch(start = CoroutineStart.LAZY) { outcome = executeWithTimeout(task) }
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                schedules.state.first { !isScheduledRunActive(it, task) }
                execution.cancel()
            }
            execution.start()
            try { execution.join() } finally { watcher.cancel() }
            outcome
        }
    }

    private suspend fun executeWithTimeout(task: ScheduledTask): ExecutionOutcome = try {
        val result = withTimeoutOrNull(task.timeoutSeconds.seconds) { execute(task) }
        outcomeFromTimedResult(task, result)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        ExecutionOutcome.Failed(error.message ?: "The task failed.", "Could not record task failure.", error)
    }

    private fun outcomeFromTimedResult(
        task: ScheduledTask,
        result: Result<Pair<String, String?>, String>?,
    ): ExecutionOutcome = when (result) {
        null -> ExecutionOutcome.Failed(
            "The task exceeded its ${task.timeoutSeconds} second timeout.",
            "Could not finish timed-out task.",
        )
        is Result.Success -> ExecutionOutcome.Finished(result.value.first, result.value.second)
        is Result.Failure -> ExecutionOutcome.Failed(result.error, "Could not record task failure.")
    }

    private suspend fun recordOutcome(task: ScheduledTask, outcome: ExecutionOutcome) {
        when (outcome) {
            is ExecutionOutcome.Finished -> finishTask(task, outcome.status, output = outcome.output)
            is ExecutionOutcome.Failed -> {
                recordTaskFailure(task, outcome.logMessage, "failed", outcome.error)
                outcome.cause?.let { cause ->
                    crashReporter.record(CrashSource.ScheduledTaskExecution, cause).handleFailure { error -> log { error } }
                }
            }
            ExecutionOutcome.Cancelled -> recordInterruptedTask(task)
        }
    }

    private suspend fun recordInterruptedTask(task: ScheduledTask) {
        recordTaskFailure(task, "Could not mark interrupted task.", "interrupted", "The task was stopped.")
    }

    private suspend fun recordTaskFailure(task: ScheduledTask, logMessage: String, status: String, error: String) {
        captureResult(logMessage) {
            finishTask(task, status, error = error)
        }.handleFailure { log { it } }
    }

    private suspend fun finishTask(task: ScheduledTask, status: String, output: String? = null, error: String? = null) {
        val finished = withContext(NonCancellable) {
            schedules.finish(task, status, output, error)
        }
        when (finished) {
            is Result.Success -> if (currentCoroutineContext().isActive) {
                analytics.log(ScheduleAppEvent.ScheduledTaskFinished(task.action, status)).handleFailure { log { it } }
            }
            is Result.Failure -> log { finished.error }
        }
    }

    private suspend fun execute(task: ScheduledTask): Result<Pair<String, String?>, String> = when (val action = task.action) {
        is TaskAction.Pi -> executePi(task, action.prompt)
        is TaskAction.Shell -> executeShell(task, action.command)
        is TaskAction.AndroidIntent -> executeIntent(task, action.intent)
    }

    private suspend fun prepareDeviceSetup() {
        setup.start()
        virtualScreenSettings.ensureLoaded().handleFailure { log { it } }
    }

    private suspend fun withPreparedDeviceSocket(
        block: suspend () -> Result<Pair<String, String?>, String>,
    ): Result<Pair<String, String?>, String> {
        prepareDeviceSetup()
        val retention = socketGateway.retain().getOrElse { return Result.Failure(it) }
        return try {
            block()
        } finally {
            withContext(NonCancellable) {
                captureResult("Could not release device socket.") { socketGateway.release(retention) }
                    .handleFailure { log { it } }
            }
        }
    }

    private suspend fun executePi(task: ScheduledTask, prompt: String): Result<Pair<String, String?>, String> {
        val active = schedules.requireActive(task).getOrElse { return Result.Failure(it) }
        return withPreparedDeviceSocket {
            val output = projects.runScheduledTurn(active.cwd, prompt).getOrElse { return@withPreparedDeviceSocket Result.Failure(it) }
            Result.Success("completed" to output)
        }
    }

    private suspend fun executeShell(task: ScheduledTask, command: String): Result<Pair<String, String?>, String> {
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            withContext(dispatchers.io) { executeShellWithOwner(task, command) }
        } finally {
            projectLock.releaseProjectChange(reservation)
        }
    }

    private suspend fun executeShellWithOwner(task: ScheduledTask, command: String): Result<Pair<String, String?>, String> {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly, task.cwd)
        return try {
            currentCoroutineContext().ensureActive()
            schedules.requireActive(task).getOrElse { return Result.Failure(it) }
            withPreparedDeviceSocket { runShellCommand(task.cwd, command, owner) }
        } finally {
            withContext(NonCancellable) {
                captureResult("Could not unregister device control.") { deviceControl.unregister(owner) }
                    .handleFailure { log { it } }
            }
        }
    }

    private suspend fun runShellCommand(cwd: String, command: String, owner: String): Result<Pair<String, String?>, String> {
        val output = launcher.runShell(cwd, command, owner, DisplayPolicy.VirtualOnly, 16384)
            .getOrElse { return Result.Failure(it) }
        val text = output.output + output.errors
        return if (output.exitCode == 0) Result.Success("completed" to text.takeLast(16384))
        else Result.Failure("Shell exited with ${output.exitCode}.\n${text.takeLast(4096)}")
    }

    private suspend fun executeIntent(task: ScheduledTask, intent: IntentLaunchSpec): Result<Pair<String, String?>, String> {
        DeviceActions.validateIntent(intent).getOrElse { return Result.Failure(it.message) }
        prepareDeviceSetup()
        setup.awaitConnection().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        schedules.requireActive(task).getOrElse { return Result.Failure(it) }
        deviceControl.launchScheduledIntent(intent).getOrElse { return Result.Failure(it.message) }
        return Result.Success("dispatched" to null)
    }

    private fun stopIfIdle() {
        if (activeRuns > 0) return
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
