package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import java.io.Reader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

suspend fun readCommandTail(reader: Reader, limit: Int): Result<String, String> {
    return captureResult({ currentCoroutineContext().ensureActive(); it.message ?: "Could not read command output." }) {
        val text = StringBuilder()
        val buffer = CharArray(2048)
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) break
            text.appendRange(buffer, 0, count)
            if (text.length > limit) text.delete(0, text.length - limit)
        }
        text.toString()
    }
}
