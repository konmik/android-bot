package com.zoffl.mybot.schedule

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun readShellOutput(input: InputStream): String {
    try {
        val text = StringBuilder()
        input.reader().use { reader ->
            val buffer = CharArray(2048)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                text.appendRange(buffer, 0, count)
                if (text.length > 16384) text.delete(0, text.length - 16384)
            }
        }
        return text.toString()
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw error
    }
}
