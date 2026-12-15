package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class HiddenShell(private val ioDispatcher: CoroutineDispatcher) {
    suspend fun command(vararg args: String): Result<String, DeviceError> = withContext(ioDispatcher) {
        val process = try { ProcessBuilder(*args).redirectErrorStream(true).start() }
        catch (error: Exception) { return@withContext Result.Failure(DeviceError("adb_failed", error.message ?: "Could not start ADB command.")) }
        val timeout = if (args.isNotEmpty() && args[0] == "input") 7.seconds else 5.seconds
        try {
            withTimeout(timeout) {
                coroutineScope {
                    val output = async {
                        val result = StringBuilder()
                        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val line = reader.readLine() ?: break
                                if (result.length < 65536) result.append(line).append('\n')
                            }
                        }
                        result.toString()
                    }
                    val code = process.waitFor()
                    val text = output.await()
                    if (code != 0) Result.Failure(DeviceError("adb_failed", text)) else Result.Success(text)
                }
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure(DeviceError("adb_failed", "ADB command timed out."))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(DeviceError("adb_failed", error.message ?: "ADB command failed."))
        } finally {
            if (process.isAlive) process.destroyForcibly()
            captureResult({}) { process.inputStream.close() }.handleFailure { }
            captureResult({}) { process.outputStream.close() }.handleFailure { }
            captureResult({}) { process.errorStream.close() }.handleFailure { }
        }
    }
}
