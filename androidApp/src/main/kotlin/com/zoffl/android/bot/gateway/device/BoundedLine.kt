package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import java.io.Reader
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

suspend fun readBoundedLine(
    reader: Reader,
    maximumChars: Int,
    overflowError: DeviceError,
    ioDispatcher: CoroutineDispatcher,
): Result<String?, DeviceError> = withContext(ioDispatcher) {
    readBoundedLineBlocking(coroutineContext, reader, maximumChars, overflowError)
}

private fun readBoundedLineBlocking(
    context: CoroutineContext,
    reader: Reader,
    maximumChars: Int,
    overflowError: DeviceError,
): Result<String?, DeviceError> {
    val line = StringBuilder()
    while (true) {
        context.ensureActive()
        val completed = processLineChar(reader, line, reader.read(), maximumChars, overflowError)
        if (completed != null) return completed
    }
}

private fun processLineChar(
    reader: Reader,
    line: StringBuilder,
    value: Int,
    maximumChars: Int,
    overflowError: DeviceError,
): Result<String?, DeviceError>? = when (value) {
    -1 -> finishEof(line)
    '\n'.code -> Result.Success(line.toString())
    '\r'.code -> null
    else -> appendOrOverflow(reader, line, value, maximumChars, overflowError)
}

private fun finishEof(line: StringBuilder): Result<String?, DeviceError> =
    Result.Success(if (line.isNotEmpty()) line.toString() else null)

private fun appendOrOverflow(
    reader: Reader,
    line: StringBuilder,
    value: Int,
    maximumChars: Int,
    overflowError: DeviceError,
): Result<String?, DeviceError>? {
    if (line.length >= maximumChars) {
        drainLine(reader)
        return Result.Failure(overflowError)
    }
    line.append(value.toChar())
    return null
}

private fun drainLine(reader: Reader) {
    do {
        val remaining = reader.read()
    } while (remaining != -1 && remaining != '\n'.code)
}
