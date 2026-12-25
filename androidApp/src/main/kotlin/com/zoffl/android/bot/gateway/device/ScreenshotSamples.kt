package com.zoffl.android.bot.gateway.device

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.core.graphics.scale
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

suspend fun sampleScreenshot(encodedPng: String, ioDispatcher: CoroutineDispatcher): Result<IntArray, DeviceError> = withContext(ioDispatcher) {
    val bytes = captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Unreadable screenshot") }) {
        Base64.decode(encodedPng, Base64.DEFAULT)
    }.getOrElse { return@withContext Result.Failure(it) }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        ?: return@withContext Result.Failure(DeviceError("screenshot_failed", "Unreadable screenshot"))
    try {
        val sample = bitmap.scale(64, 64)
        try {
            val pixels = IntArray(4096)
            sample.getPixels(pixels, 0, 64, 0, 0, 64, 64)
            Result.Success(pixels)
        } finally { if (sample !== bitmap) sample.recycle() }
    } finally { bitmap.recycle() }
}

fun screenshotSamplesDiffer(current: IntArray, baseline: IntArray): Boolean = current.indices.count { index ->
    val first = current[index]; val second = baseline[index]
    abs((first shr 16 and 255) - (second shr 16 and 255)) +
        abs((first shr 8 and 255) - (second shr 8 and 255)) +
        abs((first and 255) - (second and 255)) > 60
} > 8
