package com.zoffl.mybot.service.schedule

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.BuildConfig
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import android.R.drawable.ic_lock_idle_alarm
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.gateway.runtime.AgentInstaller

class ScheduleReceiver(private val schedules: ScheduleTasks, private val installer: AgentInstaller, private val ioDispatcher: CoroutineDispatcher) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
            val pending = goAsync()
            CoroutineScope(ioDispatcher).launch {
                try {
                    installer.refreshTimezones().handleFailure { Log.w("ScheduleReceiver", it) }
                    schedules.restore().getOrElse { return@launch }
                } finally { pending.finish() }
            }
        } else if (intent.action == "com.zoffl.mybot.SCHEDULE_DUE") {
            context.startForegroundService(Intent(context, ScheduleService::class.java).putExtras(intent))
        } else {
            schedules.restore().getOrElse { return }
        }
    }
}

class ScheduleService(
    private val schedules: ScheduleTasks,
    private val setup: AndroidAdbSetup,
    private val promptRunner: ScheduledPromptRunner,
    private val ioDispatcher: CoroutineDispatcher,
) : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var latestStartId = 0
    private val running = mutableSetOf<Job>()

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("schedule", "Scheduled tasks", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(2, Notification.Builder(this, "schedule").setSmallIcon(ic_lock_idle_alarm)
            .setContentTitle(BuildConfig.APP_NAME).setContentText("Running scheduled tasks").setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        latestStartId = startId
        val id = intent?.getStringExtra("id")
        val generation = intent?.getStringExtra("generation")
        val due = intent?.getStringExtra("due")
        if (id == null || generation == null || due == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        val work = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            val task = schedules.claim(id, generation, due, coroutineContext[Job]!!).getOrElse {
                Log.w("ScheduleService", it)
                return@launch
            }
            if (task != null) {
                val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mybot:schedule")
                try {
                    wake.acquire((task.timeoutSeconds + 15) * 1000)
                    val result = withTimeout(task.timeoutSeconds.seconds) {
                        when (val action = task.action) {
                            is TaskAction.Pi -> promptRunner.execute(task, action)
                            is TaskAction.AndroidIntent -> {
                                setup.awaitConnection().getOrElse { return@withTimeout Result.Failure(it) }
                                schedules.execute(task)
                            }
                            is TaskAction.Shell -> schedules.execute(task)
                        }
                    }
                    when (result) {
                        is Result.Success -> schedules.finish(task, result.value.first, result.value.second)
                        is Result.Failure -> schedules.finish(task, "failed", error = result.error)
                    }.handleFailure { Log.w("ScheduleService", it) }
                } catch (_: TimeoutCancellationException) {
                    schedules.finish(task, "failed", error = "The task exceeded its ${task.timeoutSeconds} second timeout.").handleFailure { Log.w("ScheduleService", it) }
                } catch (_: CancellationException) {
                    schedules.finish(task, "interrupted", error = "The task was stopped.").handleFailure { Log.w("ScheduleService", it) }
                } catch (error: Exception) {
                    schedules.finish(task, "failed", error = error.message ?: "The task failed.").handleFailure { Log.w("ScheduleService", it) }
                } finally { if (wake.isHeld) wake.release() }
            }
        }
        running.add(work)
        work.invokeOnCompletion {
            scope.launch {
                running.remove(work)
                stopIfIdle()
            }
        }
        work.start()
        return START_NOT_STICKY
    }

    private fun stopIfIdle() {
        if (running.isNotEmpty()) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(latestStartId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
