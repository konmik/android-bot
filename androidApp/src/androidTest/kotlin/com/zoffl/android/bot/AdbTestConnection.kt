package com.zoffl.android.bot

import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope

suspend fun connectTestAdb(port: Int, automation: UiAutomation) = supervisorScope {
    automation.serviceInfo = automation.serviceInfo.apply {
        flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    var authorized = false
    val connection = async(Dispatchers.IO) {
        testAdbConnection().connect(port, allowAuthorizationPrompt = true).flatMap { testAdbSetup().enableAutoConnect() }
    }
    while (!connection.isCompleted) {
        automation.clearCache()
        val root = automation.windows.asSequence().mapNotNull { it.root }
            .firstOrNull { it.packageName?.toString() == "com.android.systemui" &&
                it.findAccessibilityNodeInfosByText("Allow USB debugging?").isNotEmpty() }
        if (root != null) {
            root.findAccessibilityNodeInfosByText("Always allow from this computer")
                .firstOrNull { it.isCheckable && !it.isChecked }
                ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val allow = root.findAccessibilityNodeInfosByText("Allow")
                .firstOrNull { it.text?.toString() == "Allow" && it.isClickable }
            if (allow?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) authorized = true
        }
        delay(100)
    }
    val result = connection.await()
    if (result is Result.Failure && authorized) testAdbSetup().connect(port) else result
}
