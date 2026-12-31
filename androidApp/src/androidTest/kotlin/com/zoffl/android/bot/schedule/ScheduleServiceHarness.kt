package com.zoffl.android.bot.schedule

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.di.componentModule
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.WakeLockTicket
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.koin.mp.KoinPlatform

fun scheduleDueIntent(context: Context, task: ScheduledTask): Intent =
    scheduleDueIntent(context, task.id, task.generation, task.nextRunAt)

fun scheduleDueIntent(context: Context, id: String, generation: String, due: String?): Intent =
    Intent(context, ScheduleService::class.java)
        .putExtra("id", id)
        .putExtra("generation", generation)
        .putExtra("due", due)

class TrackingWakeLock {
    private var nextId = 0L
    @Volatile
    private var released = CompletableDeferred<Unit>()

    val mock: ScheduleWakeLock = mockk {
        every { acquire(any()) } answers { WakeLockTicket(++nextId) }
        every { release(any()) } answers { released.complete(Unit) }
    }

    fun prepareRun(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { released = it }
}

suspend fun withRunningScheduleService(
    context: Context,
    createService: () -> ScheduleService,
    block: suspend () -> Unit,
) {
    awaitScheduleServiceStopped(context)
    val koin = KoinPlatform.getKoin()
    koin.declare(createService(), allowOverride = true)
    try {
        block()
    } finally {
        context.stopService(Intent(context, ScheduleService::class.java))
        awaitScheduleServiceStopped(context)
        koin.loadModules(listOf(componentModule()))
    }
}

@Suppress("DEPRECATION")
private suspend fun awaitScheduleServiceStopped(context: Context) {
    val manager = context.getSystemService(ActivityManager::class.java)
    val target = ScheduleService::class.java.name
    withTimeout(15_000) {
        while (manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == target }) {
            delay(25)
        }
    }
}
