package com.zoffl.android.bot.util

fun runQuietly(block: () -> Unit) {
    try { block() } catch (_: Exception) { }
}
