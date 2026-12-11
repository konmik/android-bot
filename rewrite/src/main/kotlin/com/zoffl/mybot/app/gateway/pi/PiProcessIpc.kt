package com.zoffl.mybot.app.gateway.pi

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult

const val IPC_MSG_ATTACH = 1
const val IPC_MSG_LINE = 2
const val IPC_MSG_APP_VISIBILITY = 3
const val IPC_MSG_READY = 10
const val IPC_MSG_UNAVAILABLE = 11
const val IPC_KEY_ERROR = "error"
const val IPC_KEY_APP_VISIBLE = "app_visible"
private const val KEY_CHUNK = "chunk"
private const val KEY_FINAL = "final"
private const val CHUNK_SIZE = 32_768
private const val SEND_FAILED_ERROR = "Could not send message to the Pi process."

fun sendAttach(messenger: Messenger, replyTo: Messenger, appVisible: Boolean): Result<Unit, String> =
    sendControl(messenger, IPC_MSG_ATTACH, replyTo = replyTo, appVisible = appVisible)

fun sendAppVisibility(messenger: Messenger, replyTo: Messenger, appVisible: Boolean): Result<Unit, String> =
    sendControl(messenger, IPC_MSG_APP_VISIBILITY, replyTo = replyTo, appVisible = appVisible)

fun sendReady(messenger: Messenger): Result<Unit, String> =
    sendControl(messenger, IPC_MSG_READY)

fun sendUnavailable(messenger: Messenger, error: String): Result<Unit, String> =
    sendControl(messenger, IPC_MSG_UNAVAILABLE, error = error)

fun sendLine(messenger: Messenger, line: String): Result<Unit, String> =
    captureResult(SEND_FAILED_ERROR) {
        var offset = 0
        do {
            val end = minOf(offset + CHUNK_SIZE, line.length)
            val isFinal = end >= line.length
            val frame = Message.obtain(null, IPC_MSG_LINE).apply {
                data = Bundle().apply {
                    putString(KEY_CHUNK, line.substring(offset, end))
                    putBoolean(KEY_FINAL, isFinal)
                }
            }
            messenger.send(frame)
            offset = end
        } while (!isFinal)
    }

private fun sendControl(
    messenger: Messenger,
    what: Int,
    error: String? = null,
    replyTo: Messenger? = null,
    appVisible: Boolean? = null,
): Result<Unit, String> = captureResult(SEND_FAILED_ERROR) {
    val frame = Message.obtain(null, what)
    frame.replyTo = replyTo
    frame.data = Bundle().apply {
        if (error != null) putString(IPC_KEY_ERROR, error)
        if (appVisible != null) putBoolean(IPC_KEY_APP_VISIBLE, appVisible)
    }
    messenger.send(frame)
}

class PiLineAssembler {
    private val buffer = StringBuilder()

    fun appendChunk(message: Message): String? {
        val chunk = message.data.getString(KEY_CHUNK) ?: return null
        buffer.append(chunk)
        if (!message.data.getBoolean(KEY_FINAL, true)) return null
        val line = buffer.toString()
        buffer.setLength(0)
        return line
    }

    fun clear() {
        buffer.setLength(0)
    }
}
