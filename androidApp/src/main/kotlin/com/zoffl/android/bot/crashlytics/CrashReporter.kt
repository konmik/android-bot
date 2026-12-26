package com.zoffl.android.bot.crashlytics

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.cancellation.CancellationException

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

class CrashReporter(private val context: Context) {
    fun record(source: CrashSource, throwable: Throwable): Result<Unit, String> {
        if (throwable is CancellationException) return Result.Success(Unit)
        return captureResult("Could not record non-fatal exception.") {
            if (FirebaseApp.getApps(context).isEmpty()) return@captureResult
            FirebaseCrashlytics.getInstance().recordException(sanitizeCrashThrowable(source, throwable))
        }
    }
}
