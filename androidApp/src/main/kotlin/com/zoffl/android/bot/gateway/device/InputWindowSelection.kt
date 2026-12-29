package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.view.WindowManager

@SuppressLint("PrivateApi")
fun selectInputWindow(windows: Array<*>, displayId: Int, packageName: String, uid: Int): Any? {
    val windowClass = Class.forName("android.view.InputWindowHandle")
    val excluded = excludedInputConfigMask()
    for (window in windows) {
        if (!isCandidateInputWindow(windowClass, window, displayId, excluded)) continue
        return if (matchesWindowOwner(windowClass, window, packageName, uid)) window else null
    }
    return null
}

@SuppressLint("PrivateApi")
private fun excludedInputConfigMask(): Int {
    val configClass = Class.forName("android.os.InputConfig")
    return configClass.getField("NOT_VISIBLE").getInt(null) or configClass.getField("NOT_FOCUSABLE").getInt(null)
}

private fun isCandidateInputWindow(windowClass: Class<*>, window: Any?, displayId: Int, excluded: Int): Boolean {
    if (!isVisibleOnDisplay(windowClass, window, displayId, excluded)) return false
    val type = windowClass.getField("layoutParamsType").getInt(window)
    return isSelectableWindowType(type) && windowClass.getField("token").get(window) != null
}

private fun isVisibleOnDisplay(windowClass: Class<*>, window: Any?, displayId: Int, excluded: Int): Boolean =
    windowClass.getField("displayId").getInt(window) == displayId &&
        windowClass.getField("inputConfig").getInt(window) and excluded == 0

private fun isSelectableWindowType(type: Int): Boolean =
    isApplicationWindowType(type) || isSubWindowType(type)

private fun isApplicationWindowType(type: Int): Boolean =
    type >= WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW &&
        type <= WindowManager.LayoutParams.LAST_APPLICATION_WINDOW

private fun isSubWindowType(type: Int): Boolean =
    type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW &&
        type <= WindowManager.LayoutParams.LAST_SUB_WINDOW

private fun matchesWindowOwner(windowClass: Class<*>, window: Any?, packageName: String, uid: Int): Boolean =
    windowClass.getField("ownerUid").getInt(window) == uid &&
        packageName == windowClass.getField("packageName").get(window)
