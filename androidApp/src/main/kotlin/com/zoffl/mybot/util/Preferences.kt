package com.zoffl.mybot.util

import android.content.SharedPreferences
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

fun SharedPreferences.commitChanges(message: String, changes: SharedPreferences.Editor.() -> Unit): Result<Unit, String> =
    captureResult({ it.message ?: message }) {
        val editor = edit()
        editor.changes()
        if (!editor.commit()) return Result.Failure(message)
    }
