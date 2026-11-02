package com.zoffl.mybot.stateful.chat

data class ScheduledRun(
    val id: String,
    val taskName: String?,
    val cwd: String,
    val sessionId: String,
    val startedAt: String,
    val status: String,
    val startedLabel: String,
    val error: String? = null,
)
