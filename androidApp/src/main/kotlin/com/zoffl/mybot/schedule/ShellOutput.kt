package com.zoffl.mybot.schedule

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

suspend fun readShellOutput(input: InputStream): Result<String, String> {
    return captureResult({ currentCoroutineContext().ensureActive(); it.message ?: "Could not read the shell output." }) {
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
        text.toString()
    }
}
