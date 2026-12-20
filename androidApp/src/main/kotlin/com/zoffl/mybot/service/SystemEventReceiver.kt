package com.zoffl.mybot.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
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
        if (intent.action == "com.zoffl.mybot.SCHEDULE_DUE") {
            try {
                context.startForegroundService(
                    Intent().setClassName(context, "com.zoffl.mybot.service.schedule.ScheduleService").putExtras(intent),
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
                                    Intent().setClassName(context, "com.zoffl.mybot.service.SessionService")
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
