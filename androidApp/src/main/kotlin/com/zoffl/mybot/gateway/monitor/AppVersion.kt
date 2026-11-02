package com.zoffl.mybot.gateway.monitor

import android.app.Application

class AndroidAppVersion(private val app: Application) {
    fun read() = app.packageManager.getPackageInfo(app.packageName, 0).versionName
}
