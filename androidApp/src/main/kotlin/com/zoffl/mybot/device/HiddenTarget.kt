package com.zoffl.mybot.device

import android.graphics.Bitmap
import android.hardware.display.VirtualDisplay
import android.media.ImageReader

internal class HiddenTarget(val display: VirtualDisplay, val reader: ImageReader) {
    val displayId = display.display.displayId
    var taskId = -1
    val taskIds = HashSet<Int>()
    var released = false
    @Volatile var takenOver = false
    @Volatile var frame: Bitmap? = null
    @Volatile var frameAt = 0L
    @Volatile var captureAfter = 0L
}

