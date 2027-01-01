package com.zoffl.android.bot

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.crashlytics.CrashSource
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SystemEventReceiver(
    private val schedules: ScheduleTasks,
    private val installer: AgentInstaller,
    private val setup: AndroidAdbSetup,
    private val dispatchers: AppDispatchers,
    private val crashReporter: CrashReporter,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.zoffl.android.bot.SCHEDULE_DUE") {
            try {
                context.startForegroundService(
                    Intent().setClassName(context, "com.zoffl.android.bot.ScheduleService").putExtras(intent),
                )
            } catch (error: ForegroundServiceStartNotAllowedException) {
                log(throwable = error) { "Could not start schedule service." }
                recordBroadcastCrash(CrashSource.ScheduleServiceStart, error)
            }
            return
        }
        val action = intent.action
        val pending = goAsync()
        val scope = CoroutineScope(Job() + dispatchers.io)
        scope.launch {
            try {
                captureResult("Could not process system broadcast.") {
                    if (action == Intent.ACTION_TIMEZONE_CHANGED) {
                        installer.refreshTimezones().handleFailure { log { it } }
                    }
                    schedules.restore().handleFailure { log { it } }
                    if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                        if (setup.start()) {
                            try {
                                context.startForegroundService(
                                    Intent().setClassName(context, "com.zoffl.android.bot.SessionService")
                                        .setAction(SessionService.RECOVER_DEVICE_CONTROL),
                                )
                            } catch (error: ForegroundServiceStartNotAllowedException) {
                                log(throwable = error) { "Could not start session service." }
                                crashReporter.record(CrashSource.SessionServiceStart, error).handleFailure { log { it } }
                            }
                        }
                    }
                }.handleFailure { log { it } }
            } finally {
                pending?.finish()
                scope.cancel()
            }
        }
    }

    private fun recordBroadcastCrash(source: CrashSource, error: Throwable) {
        val pending = goAsync()
        val scope = CoroutineScope(Job() + dispatchers.io)
        scope.launch {
            try {
                crashReporter.record(source, error).handleFailure { log { it } }
            } finally {
                pending?.finish()
                scope.cancel()
            }
        }
    }
}
