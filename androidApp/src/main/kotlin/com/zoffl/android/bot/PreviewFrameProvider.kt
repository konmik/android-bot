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
import kotlinx.coroutines.runBlocking

class PreviewFrameProvider(
    private val previewSurface: PreviewSurfaceGateway,
    private val dispatchers: AppDispatchers,
) : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != 2000) throw SecurityException("Only Android shell can render preview frames.")
        return handleAuthorizedCall(method, extras)
    }

    private fun handleAuthorizedCall(method: String, extras: Bundle?): Bundle {
        if (method != "preview-frame") return Bundle().apply { putString("error", "Invalid preview request.") }
        return renderPreviewBundle(extractHardwareBuffer(extras))
    }

    private fun extractHardwareBuffer(extras: Bundle?): HardwareBuffer? {
        if (extras == null) return null
        return extras.getParcelable("buffer", HardwareBuffer::class.java)
    }

    private fun renderPreviewBundle(buffer: HardwareBuffer?): Bundle {
        val rendered = if (buffer == null) false else buffer.use(::renderBuffer)
        return Bundle().apply { putBoolean("rendered", rendered) }
    }

    private fun renderBuffer(frame: HardwareBuffer): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        return try {
            runBlocking(dispatchers.io) {
                previewSurface.renderHardwareBuffer(frame)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        throw UnsupportedOperationException()

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
