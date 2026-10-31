package com.zoffl.mybot.storage

import android.content.SharedPreferences
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult

fun SharedPreferences.commitChanges(message: String, changes: SharedPreferences.Editor.() -> Unit): Result<Unit, String> =
    captureResult({ it.message ?: message }) {
        val editor = edit()
        editor.changes()
        if (!editor.commit()) return Result.Failure(message)
    }
