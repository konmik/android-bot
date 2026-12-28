package com.zoffl.android.bot

import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

fun ComposeContentTestRule.captureDialog(name: String) {
    waitForIdle()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.waitForIdle(500, 5_000)
    val screenshot = instrumentation.uiAutomation.takeScreenshot()
    File(instrumentation.targetContext.cacheDir, name).outputStream().use {
        screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
    screenshot.recycle()
}
