package com.zoffl.android.bot.gateway.schedule

import com.zoffl.android.bot.util.AppDispatchers
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.core.net.toUri
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.withContext

data class WakeLockTicket(val id: Long)

class ScheduleWakeLock(private val app: Application) {
    private val sequence = AtomicLong(0L)
    private val locks = ConcurrentHashMap<WakeLockTicket, PowerManager.WakeLock>()

    fun acquire(timeoutMs: Long): WakeLockTicket {
        val ticket = WakeLockTicket(sequence.incrementAndGet())
        val wake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "com.zoffl.android.bot:schedule")
        wake.acquire(timeoutMs)
        locks[ticket] = wake
        return ticket
    }

    fun release(ticket: WakeLockTicket) {
        val wake = locks.remove(ticket) ?: return
        captureResult("Could not release wake lock.") { if (wake.isHeld) wake.release() }
    }
}

data class ScheduleAccess(
    val exactAlarmsAllowed: Boolean,
    val notificationsAllowed: Boolean,
    val settingsAction: String,
    val settingsData: String,
)

class AndroidScheduleAlarms(private val app: Application, private val dispatchers: AppDispatchers) {
    private val manager = app.getSystemService(AlarmManager::class.java)

    fun currentTime(): Instant = Instant.now()

    fun openExactAlarmSettings(): Result<Unit, String> = captureResult("Could not open alarm settings.") {
        val intent = Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            "package:${app.packageName}".toUri(),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(intent)
    }

    suspend fun canSchedule(): Result<Boolean, String> = withContext(dispatchers.io) {
        captureResult("Could not check exact alarm permission.") { manager.canScheduleExactAlarms() }
    }

    suspend fun access(): Result<ScheduleAccess, String> = withContext(dispatchers.io) {
        captureResult("Could not check schedule permissions.") {
            ScheduleAccess(
                exactAlarmsAllowed = manager.canScheduleExactAlarms(),
                notificationsAllowed = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
                settingsAction = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                settingsData = "package:${app.packageName}",
            )
        }
    }

    suspend fun arm(id: String, generation: String, nextRunAt: String?, now: Instant): Result<Unit, String> = withContext(dispatchers.io) {
        armOnIo(id, generation, nextRunAt, now)
    }

    private fun armOnIo(id: String, generation: String, nextRunAt: String?, now: Instant): Result<Unit, String> {
        val due = nextRunAt ?: return Result.Failure("The scheduled occurrence is missing.")
        return captureResult(::scheduleTaskError) {
            val pending = PendingIntent.getBroadcast(app, 0, intent(id, generation, nextRunAt), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, maxOf(Instant.parse(due).toEpochMilli(), now.toEpochMilli() + 100), pending)
        }
    }

    private fun scheduleTaskError(error: Exception): String = error.message ?: "Could not schedule the task."

    suspend fun cancel(id: String, generation: String, nextRunAt: String?): Result<Unit, String> = withContext(dispatchers.io) {
        captureResult({ it.message ?: "Could not cancel the task alarm." }) {
            val pending = PendingIntent.getBroadcast(app, 0, intent(id, generation, nextRunAt), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            if (pending != null) { manager.cancel(pending); pending.cancel() }
        }
    }

    private fun intent(id: String, generation: String, nextRunAt: String?) = Intent()
        .setClassName(app, "com.zoffl.android.bot.SystemEventReceiver").setAction("com.zoffl.android.bot.SCHEDULE_DUE")
        .setData("com.zoffl.android.bot.schedule:$id".toUri()).putExtra("id", id).putExtra("generation", generation).putExtra("due", nextRunAt)
}
