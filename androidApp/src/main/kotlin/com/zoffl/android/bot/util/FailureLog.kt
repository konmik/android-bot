package com.zoffl.android.bot.util

import android.util.Log

fun Result<*, String>.logFailure(tag: String) {
    if (this is Result.Failure) Log.w(tag, error)
}
