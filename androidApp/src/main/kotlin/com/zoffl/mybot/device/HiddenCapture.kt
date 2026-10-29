package com.zoffl.mybot.device

import android.content.Context
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.util.Base64
import android.util.DisplayMetrics
import androidx.core.graphics.scale
import kotlin.math.roundToInt
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import android.os.SystemClock

class HiddenCapture(private val context: Context, private val displays: HiddenDisplayController) {
    fun geometry(displayId: Int): Result<JSONObject, DeviceError> {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        return Result.Success(JSONObject().put("displayId", displayId).put("rotation", display.rotation).put("screenWidth", metrics.widthPixels).put("screenHeight", metrics.heightPixels))
    }

    fun capture(target: HiddenTarget?, displayId: Int): Result<JSONObject, DeviceError> {
        val result = geometry(displayId).getOrElse { return Result.Failure(it) }
        val bitmap: Bitmap
        if (target == null) {
            val process = ProcessBuilder("screencap", "-p").start()
            try {
                val decoded = BitmapFactory.decodeStream(process.inputStream)
                if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0 || decoded == null) return Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
                bitmap = decoded
            } finally {
                process.destroyForcibly()
            }
        } else {
            val deadline = SystemClock.uptimeMillis() + 3000
            while ((target.frame == null || target.frameAt < target.captureAfter) && SystemClock.uptimeMillis() < deadline) {
                displays.guard(target).handleFailure { return Result.Failure(it) }
                Thread.sleep(50)
            }
            synchronized(target) {
                if (target.frame == null || target.frameAt < target.captureAfter) return Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
                bitmap = target.frame!!.copy(Bitmap.Config.ARGB_8888, false)!!
            }
        }
        try {
            if (bitmap.width != result.getInt("screenWidth") || bitmap.height != result.getInt("screenHeight")) return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
            val scale = minOf(1.0, 720.0 / minOf(bitmap.width, bitmap.height))
            val scaled = bitmap.scale((bitmap.width * scale).roundToInt(), (bitmap.height * scale).roundToInt())
            try {
                val png = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.PNG, 100, png)
                result.put("width", scaled.width).put("height", scaled.height).put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP))
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
            val after = geometry(displayId).getOrElse { return Result.Failure(it) }
            if (after.getInt("rotation") != result.getInt("rotation") || after.getInt("screenWidth") != result.getInt("screenWidth") || after.getInt("screenHeight") != result.getInt("screenHeight")) return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
            if (target != null) displays.guard(target).handleFailure { return Result.Failure(it) }
            return Result.Success(result)
        } finally {
            bitmap.recycle()
        }
    }

}
