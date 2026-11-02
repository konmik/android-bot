package com.zoffl.mybot.gateway.device

import android.view.WindowManager

fun selectInputWindow(windows: Array<*>, displayId: Int, packageName: String, uid: Int): Any? {
    val windowClass = Class.forName("android.view.InputWindowHandle")
    val configClass = Class.forName("android.os.InputConfig")
    val excluded = configClass.getField("NOT_VISIBLE").getInt(null) or configClass.getField("NOT_FOCUSABLE").getInt(null)
    for (window in windows) {
        val type = windowClass.getField("layoutParamsType").getInt(window)
        if (windowClass.getField("displayId").getInt(window) == displayId &&
            windowClass.getField("inputConfig").getInt(window) and excluded == 0 &&
            (type >= WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW && type <= WindowManager.LayoutParams.LAST_APPLICATION_WINDOW ||
                type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW && type <= WindowManager.LayoutParams.LAST_SUB_WINDOW) &&
            windowClass.getField("token").get(window) != null) {
            if (windowClass.getField("ownerUid").getInt(window) != uid || packageName != windowClass.getField("packageName").get(window)) return null
            return window
        }
    }
    return null
}
