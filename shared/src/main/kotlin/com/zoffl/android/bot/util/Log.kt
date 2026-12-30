package com.zoffl.android.bot.util

import android.util.Log
import com.zoffl.android.bot.shared.BuildConfig

inline fun log(tag: String? = null, throwable: Throwable? = null, message: () -> String) {
    if (!BuildConfig.DEBUG) return
    writeLog(tag, throwable, message())
}

fun writeLog(tag: String?, throwable: Throwable?, message: String) {
    val resolvedTag = tag ?: callerClassName()
    if (throwable == null) Log.i(resolvedTag, message) else Log.i(resolvedTag, message, throwable)
}

private fun callerClassName(): String {
    val trace = Thread.currentThread().stackTrace
    val logClass = trace.first { it.methodName == "callerClassName" }.className
    val className = trace.dropWhile { it.className != logClass }
        .first { it.className != logClass }
        .className
    return className.substringAfterLast('.').substringBefore('$')
}
