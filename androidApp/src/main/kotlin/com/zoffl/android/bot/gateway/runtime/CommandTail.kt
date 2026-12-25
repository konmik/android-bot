package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.io.Reader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

suspend fun readCommandTail(reader: Reader, limit: Int, ioDispatcher: CoroutineDispatcher): Result<String, String> =
    withContext(ioDispatcher) {
        captureResult({ currentCoroutineContext().ensureActive(); it.message ?: "Could not read command output." }) {
            val text = StringBuilder()
            val buffer = CharArray(2048)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = reader.read(buffer)
                if (count < 0) break
                text.appendRange(buffer, 0, count)
                if (text.length > limit) text.delete(0, text.length - limit)
            }
            text.toString()
        }
    }
