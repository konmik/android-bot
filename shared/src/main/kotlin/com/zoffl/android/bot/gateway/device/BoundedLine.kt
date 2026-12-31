package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.runQuietly
import java.io.Closeable
import java.io.Reader
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

suspend fun <T> withCancellationAbort(onCancel: () -> Unit, block: suspend () -> T): T = coroutineScope {
    val finished = AtomicBoolean(false)
    val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
        suspendCancellableCoroutine<Nothing> { cont ->
            cont.invokeOnCancellation {
                if (!finished.get()) runQuietly(onCancel)
            }
        }
    }
    try {
        block()
    } finally {
        finished.set(true)
        cancelWatcher.cancel()
        coroutineContext.ensureActive()
    }
}

suspend fun readBoundedLine(
    reader: Reader,
    maximumChars: Int,
    overflowError: DeviceError,
    ioDispatcher: CoroutineDispatcher,
    abortTarget: Closeable? = null,
): Result<String?, DeviceError> = withContext(ioDispatcher) {
    if (abortTarget != null) {
        withCancellationAbort(abortTarget::close) {
            readBoundedLineBlocking(currentCoroutineContext(), reader, maximumChars, overflowError)
        }
    } else {
        readBoundedLineBlocking(currentCoroutineContext(), reader, maximumChars, overflowError)
    }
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
        val completed = processLineChar(context, reader, line, reader.read(), maximumChars, overflowError)
        if (completed != null) return completed
    }
}

private fun processLineChar(
    context: CoroutineContext,
    reader: Reader,
    line: StringBuilder,
    charCode: Int,
    maximumChars: Int,
    overflowError: DeviceError,
): Result<String?, DeviceError>? = when (charCode) {
    -1 -> finishEof(line)
    '\n'.code -> Result.Success(line.toString())
    '\r'.code -> null
    else -> appendOrOverflow(context, reader, line, charCode, maximumChars, overflowError)
}

private fun finishEof(line: StringBuilder): Result<String?, DeviceError> =
    Result.Success(if (line.isNotEmpty()) line.toString() else null)

private fun appendOrOverflow(
    context: CoroutineContext,
    reader: Reader,
    line: StringBuilder,
    charCode: Int,
    maximumChars: Int,
    overflowError: DeviceError,
): Result<String?, DeviceError>? {
    if (line.length >= maximumChars) {
        drainLine(context, reader)
        return Result.Failure(overflowError)
    }
    line.append(charCode.toChar())
    return null
}

private fun drainLine(context: CoroutineContext, reader: Reader) {
    do {
        context.ensureActive()
        val remaining = reader.read()
    } while (remaining != -1 && remaining != '\n'.code)
}
