package com.zoffl.mybot.gateway.device

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.core.graphics.scale
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import kotlin.math.abs

fun sampleScreenshot(encodedPng: String): Result<IntArray, DeviceError> {
    val bytes = captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Unreadable screenshot") }) {
        Base64.decode(encodedPng, Base64.DEFAULT)
    }.getOrElse { return Result.Failure(it) }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        ?: return Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
    try {
        val sample = bitmap.scale(64, 64)
        try {
            val pixels = IntArray(4096)
            sample.getPixels(pixels, 0, 64, 0, 0, 64, 64)
            return Result.Success(pixels)
        } finally { if (sample !== bitmap) sample.recycle() }
    } finally { bitmap.recycle() }
}

fun screenshotSamplesDiffer(current: IntArray, baseline: IntArray): Boolean = current.indices.count { index ->
    val first = current[index]; val second = baseline[index]
    abs((first shr 16 and 255) - (second shr 16 and 255)) +
        abs((first shr 8 and 255) - (second shr 8 and 255)) +
        abs((first and 255) - (second and 255)) > 60
} > 8
