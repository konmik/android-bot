package com.zoffl.android.bot.service.analytics

import android.util.Log
import com.zoffl.android.bot.gateway.analytics.AppAnalytics
import com.zoffl.android.bot.gateway.analytics.SetupAnalyticsStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.readiness.SetupStatus
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.logFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AnalyticsTracker(
    private val analytics: AppAnalytics,
    private val setupStore: SetupAnalyticsStore,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val setupMutex = Mutex()

    fun trackScheduledTaskCreated(schedule: TaskSchedule, action: TaskAction) {
        dispatch { analytics.logScheduledTaskCreated(schedule, action) }
    }

    fun trackScheduledTaskFinished(action: TaskAction, status: String) {
        dispatch { analytics.logScheduledTaskFinished(action, status) }
    }

    fun trackScheduledTaskCancelled() {
        dispatch { analytics.logScheduledTaskCancelled() }
    }

    fun trackScheduledTaskDeleted() {
        dispatch { analytics.logScheduledTaskDeleted() }
    }

    fun trackBotCreated() {
        dispatch { analytics.logBotCreated() }
    }

    fun trackBotDeleted() {
        dispatch { analytics.logBotDeleted() }
    }

    fun trackChatMessageSent(isOpenChat: Boolean, hasAttachments: Boolean) {
        dispatch { analytics.logChatMessageSent(isOpenChat, hasAttachments) }
    }

    fun trackProviderAuthCompleted(method: String) {
        dispatch { analytics.logProviderAuthCompleted(method) }
    }

    fun trackDefaultModelSelected() {
        dispatch { analytics.logDefaultModelSelected() }
    }

    fun trackDeviceControlConnected() {
        dispatch { analytics.logDeviceControlConnected() }
    }

    fun trackWebSearchConfigured(engineId: String) {
        dispatch { analytics.logWebSearchConfigured(engineId) }
    }

    fun trackScreenCredentialSaved(kind: CredentialKind) {
        dispatch { analytics.logScreenCredentialSaved(kind) }
    }

    fun trackBackupFinished(succeeded: Boolean) {
        dispatch { analytics.logBackupFinished(succeeded) }
    }

    fun trackVoiceDictationCompleted() {
        dispatch { analytics.logVoiceDictationCompleted() }
    }

    fun trackSetupCompletedIfReady(status: SetupStatus) {
        if (status !is SetupReady) return
        scope.launch { logSetupCompletedOnce() }
    }

    private suspend fun logSetupCompletedOnce() {
        setupMutex.withLock {
            val logged = setupStore.isSetupCompletedLogged().getOrElse {
                Log.w(TAG, it)
                return@withLock
            }
            if (logged) return@withLock
            analytics.logSetupCompleted().handleFailure {
                Log.w(TAG, it)
                return@withLock
            }
            setupStore.markSetupCompletedLogged().logFailure(TAG)
        }
    }

    private fun dispatch(action: suspend () -> Result<Unit, String>) {
        scope.launch { action().logFailure(TAG) }
    }

    private companion object {
        const val TAG = "AnalyticsTracker"
    }
}
