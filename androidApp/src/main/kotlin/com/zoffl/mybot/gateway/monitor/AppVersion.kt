package com.zoffl.mybot.gateway.monitor

import android.app.Application

fun interface AppVersion {
    fun read(): String?
}

class AndroidAppVersion(private val app: Application) : AppVersion {
    override fun read() = app.packageManager.getPackageInfo(app.packageName, 0).versionName
}
