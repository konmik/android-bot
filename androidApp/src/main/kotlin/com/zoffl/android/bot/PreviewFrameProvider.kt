package com.zoffl.android.bot

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.hardware.HardwareBuffer
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.runBlocking

class PreviewFrameProvider(
    private val previewSurface: PreviewSurfaceGateway,
    private val dispatchers: AppDispatchers,
) : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can render preview frames.")
        if (method != "preview-frame") return Bundle().apply { putString("error", "Invalid preview request.") }
        return renderPreviewFrame(extras)
    }

    private fun renderPreviewFrame(extras: Bundle?): Bundle {
        val buffer = extras?.getParcelable("buffer", HardwareBuffer::class.java)
        val rendered = buffer?.use(::renderBuffer) ?: false
        return Bundle().apply { putBoolean("rendered", rendered) }
    }

    private fun renderBuffer(frame: HardwareBuffer): Boolean =
        !Thread.currentThread().isInterrupted && try {
            runBlocking(dispatchers.io) {
                previewSurface.renderHardwareBuffer(frame) is Result.Success
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
