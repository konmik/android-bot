package com.zoffl.android.bot

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SystemEventReceiver(
    private val schedules: ScheduleTasks,
    private val installer: AgentInstaller,
    private val setup: AndroidAdbSetup,
    private val dispatchers: AppDispatchers,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.zoffl.android.bot.SCHEDULE_DUE") {
            try {
                context.startForegroundService(
                    Intent().setClassName(context, "com.zoffl.android.bot.ScheduleService").putExtras(intent),
                )
            } catch (error: ForegroundServiceStartNotAllowedException) {
                Log.w("SystemEventReceiver", "Could not start schedule service.", error)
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
                        installer.refreshTimezones().handleFailure { Log.w("SystemEventReceiver", it) }
                    }
                    schedules.restore().handleFailure { Log.w("SystemEventReceiver", it) }
                    if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                        if (setup.start()) {
                            try {
                                context.startForegroundService(
                                    Intent().setClassName(context, "com.zoffl.android.bot.SessionService")
                                        .setAction(SessionService.RECOVER_DEVICE_CONTROL),
                                )
                            } catch (error: ForegroundServiceStartNotAllowedException) {
                                Log.w("SystemEventReceiver", "Could not start session service.", error)
                            }
                        }
                    }
                }.handleFailure { Log.w("SystemEventReceiver", it) }
            } finally {
                pending?.finish()
                scope.cancel()
            }
        }
    }
}
