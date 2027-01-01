package com.zoffl.android.bot.crashlytics

import android.content.Context
import android.content.pm.PackageManager
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val CRASHLYTICS_METADATA_KEY = "firebase_crashlytics_collection_enabled"

enum class CrashSource {
    SessionForegroundStart,
    ScheduleServiceStart,
    SessionServiceStart,
    ScheduledTaskExecution,
    ChatOpen,
    ProjectBackup,
}

private fun crashSourceLabel(source: CrashSource): String = when (source) {
    CrashSource.SessionForegroundStart -> "session_foreground_start"
    CrashSource.ScheduleServiceStart -> "schedule_service_start"
    CrashSource.SessionServiceStart -> "session_service_start"
    CrashSource.ScheduledTaskExecution -> "scheduled_task_execution"
    CrashSource.ChatOpen -> "chat_open"
    CrashSource.ProjectBackup -> "project_backup"
}

private fun sanitizeCrashThrowable(source: CrashSource, throwable: Throwable): Throwable {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return sanitizeNode(throwable, crashSourceLabel(source), seen)
}

private fun sanitizeNode(
    throwable: Throwable,
    label: String?,
    seen: MutableSet<Throwable>,
): Throwable {
    seen.add(throwable)
    val typeName = throwable::class.java.name
    val message = if (label != null) "$label ($typeName)" else typeName
    val sanitizedCause = throwable.cause
        ?.takeIf { it !in seen }
        ?.let { sanitizeNode(it, null, seen) }
    return RuntimeException(message, sanitizedCause).apply {
        stackTrace = throwable.stackTrace
    }
}

private fun readBuildCrashlyticsEnabled(context: Context): Result<Boolean, String> =
    captureResult("Could not read crash reporting metadata.") {
        val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        info.metaData?.getBoolean(CRASHLYTICS_METADATA_KEY, false) == true
    }

class CrashReporter(
    private val context: Context,
    private val telemetryStore: TelemetrySettingsStore,
    private val dispatchers: AppDispatchers,
) {
    private val lock = Mutex()

    suspend fun setCollectionEnabled(enabled: Boolean): Result<Unit, String> =
        withContext(dispatchers.io) {
            lock.withLock { applyCollectionEnabled(enabled) }
        }

    suspend fun record(source: CrashSource, throwable: Throwable): Result<Unit, String> {
        if (throwable is CancellationException) return Result.Success(Unit)
        return withContext(dispatchers.io) {
            lock.withLock { recordLocked(source, throwable) }
        }
    }

    private fun applyCollectionEnabled(enabled: Boolean): Result<Unit, String> {
        if (FirebaseApp.getApps(context).isEmpty()) return Result.Success(Unit)
        return readBuildCrashlyticsEnabled(context).flatMap { buildEnabled ->
            captureResult("Could not update crash reporting setting.") {
                val crashlytics = FirebaseCrashlytics.getInstance()
                crashlytics.isCrashlyticsCollectionEnabled = enabled && buildEnabled
                if (!enabled) crashlytics.deleteUnsentReports()
            }
        }
    }

    private suspend fun recordLocked(source: CrashSource, throwable: Throwable): Result<Unit, String> =
        telemetryStore.isEnabled().flatMap { enabled ->
            if (!enabled || FirebaseApp.getApps(context).isEmpty()) Result.Success(Unit)
            else captureResult("Could not record non-fatal exception.") {
                FirebaseCrashlytics.getInstance().recordException(sanitizeCrashThrowable(source, throwable))
            }
        }
}
