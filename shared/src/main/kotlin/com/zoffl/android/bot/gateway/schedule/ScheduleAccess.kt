package com.zoffl.android.bot.gateway.schedule

data class ScheduleAccess(
    val exactAlarmsAllowed: Boolean,
    val notificationsAllowed: Boolean,
    val settingsAction: String,
    val settingsData: String,
)
