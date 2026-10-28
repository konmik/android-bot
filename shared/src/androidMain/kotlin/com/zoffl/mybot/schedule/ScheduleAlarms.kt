package com.zoffl.mybot.schedule

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import androidx.core.net.toUri
import java.time.Instant

internal interface ScheduleAlarms {
    fun canSchedule(): Boolean
    fun arm(task: ScheduledTask, now: Instant)
    fun cancel(task: ScheduledTask)
}

internal class AndroidScheduleAlarms(private val app: Application) : ScheduleAlarms {
    private val manager = app.getSystemService(AlarmManager::class.java)

    override fun canSchedule() = manager.canScheduleExactAlarms()

    override fun arm(task: ScheduledTask, now: Instant) {
        val due = requireNotNull(task.nextRunAt)
        val pending = PendingIntent.getBroadcast(app, 0, intent(task), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, maxOf(Instant.parse(due).toEpochMilli(), now.toEpochMilli() + 100), pending)
    }

    override fun cancel(task: ScheduledTask) {
        val pending = PendingIntent.getBroadcast(app, 0, intent(task), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (pending != null) { manager.cancel(pending); pending.cancel() }
    }

    private fun intent(task: ScheduledTask) = Intent(app, ScheduleReceiver::class.java).setAction("com.zoffl.mybot.SCHEDULE_DUE")
        .setData("mybot-schedule:${task.id}".toUri()).putExtra("id", task.id).putExtra("generation", task.generation).putExtra("due", task.nextRunAt)
}
