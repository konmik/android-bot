package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import java.io.Reader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

suspend fun readBoundedLine(
    reader: Reader,
    maximumChars: Int,
    overflowError: DeviceError,
    ioDispatcher: CoroutineDispatcher,
): Result<String?, DeviceError> = withContext(ioDispatcher) {
    val line = StringBuilder()
    var result: Result<String?, DeviceError>? = null
    while (result == null) {
        currentCoroutineContext().ensureActive()
        val value = reader.read()
        when {
            value == -1 -> result = Result.Success(line.toString().takeIf { it.isNotEmpty() })
            value == '\n'.code -> result = Result.Success(line.toString())
            value == '\r'.code -> {}
            line.length >= maximumChars -> {
                do { val remaining = reader.read() } while (remaining != -1 && remaining != '\n'.code)
                result = Result.Failure(overflowError)
            }
            else -> line.append(value.toChar())
        }
    }
    result
}
