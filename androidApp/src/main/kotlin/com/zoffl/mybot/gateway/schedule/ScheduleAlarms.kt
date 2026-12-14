package com.zoffl.mybot.gateway.schedule

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri
import java.time.Instant
import com.zoffl.mybot.service.schedule.ScheduleReceiver
import com.zoffl.mybot.stateful.schedule.ScheduledTask

data class ScheduleAccess(
    val exactAlarmsAllowed: Boolean,
    val notificationsAllowed: Boolean,
    val settingsAction: String,
    val settingsData: String,
)

class AndroidScheduleAlarms(private val app: Application) {
    private val manager = app.getSystemService(AlarmManager::class.java)

    fun currentTime(): Instant = Instant.now()

    fun canSchedule() = manager.canScheduleExactAlarms()

    fun access(): ScheduleAccess = ScheduleAccess(
        exactAlarmsAllowed = canSchedule(),
        notificationsAllowed = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
        settingsAction = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
        settingsData = "package:${app.packageName}",
    )

    fun arm(task: ScheduledTask, now: Instant): Result<Unit, String> {
        val due = task.nextRunAt ?: return Result.Failure("The scheduled occurrence is missing.")
        return captureResult({ it.message ?: "Could not schedule the task." }) {
        val pending = PendingIntent.getBroadcast(app, 0, intent(task), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, maxOf(Instant.parse(due).toEpochMilli(), now.toEpochMilli() + 100), pending)
        }
    }

    fun cancel(task: ScheduledTask): Result<Unit, String> = captureResult({ it.message ?: "Could not cancel the task alarm." }) {
        val pending = PendingIntent.getBroadcast(app, 0, intent(task), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (pending != null) { manager.cancel(pending); pending.cancel() }
    }

    private fun intent(task: ScheduledTask) = Intent(app, ScheduleReceiver::class.java).setAction("com.zoffl.mybot.SCHEDULE_DUE")
        .setData("mybot-schedule:${task.id}".toUri()).putExtra("id", task.id).putExtra("generation", task.generation).putExtra("due", task.nextRunAt)
}
