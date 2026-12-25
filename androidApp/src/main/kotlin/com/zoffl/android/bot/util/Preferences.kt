package com.zoffl.android.bot.util

import android.content.SharedPreferences
fun SharedPreferences.commitChanges(message: String, changes: SharedPreferences.Editor.() -> Unit): Result<Unit, String> =
    captureResult({ it.message ?: message }) {
        val editor = edit()
        editor.changes()
        if (!editor.commit()) return Result.Failure(message)
    }
