package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class HiddenShell(private val ioDispatcher: CoroutineDispatcher) {
    suspend fun command(vararg args: String): Result<String, DeviceError> = withContext(ioDispatcher) {
        runCommand(args)
    }

    private suspend fun runCommand(args: Array<out String>): Result<String, DeviceError> {
        val started = startProcess(args)
        if (started is Result.Failure) return started
        return awaitProcess((started as Result.Success).value, commandTimeout(args))
    }

    private fun startProcess(args: Array<out String>): Result<Process, DeviceError> = try {
        Result.Success(ProcessBuilder(*args).redirectErrorStream(true).start())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(adbError(error.message, "Could not start ADB command."))
    }

    private suspend fun awaitProcess(process: Process, timeout: Duration): Result<String, DeviceError> = try {
        withTimeout(timeout) { collectProcessOutput(process) }
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.Failure(DeviceError("adb_failed", "ADB command timed out."))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(adbError(error.message, "ADB command failed."))
    } finally {
        closeProcess(process)
    }

    private suspend fun collectProcessOutput(process: Process): Result<String, DeviceError> = coroutineScope {
        val result = StringBuilder()
        val output = launch { readProcessOutput(process, result) }
        val code = process.waitFor()
        output.join()
        processResult(code, result.toString())
    }

    private suspend fun readProcessOutput(process: Process, result: StringBuilder) {
        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = reader.readLine() ?: break
                appendOutputLine(result, line)
            }
        }
    }

    private fun appendOutputLine(result: StringBuilder, line: String) {
        if (result.length < 65536) result.append(line).append('\n')
    }

    private fun processResult(code: Int, text: String): Result<String, DeviceError> =
        if (code != 0) Result.Failure(DeviceError("adb_failed", text)) else Result.Success(text)

    private fun commandTimeout(args: Array<out String>): Duration {
        if (args.isEmpty()) return 5.seconds
        return timeoutForCommand(args[0])
    }

    private fun timeoutForCommand(command: String): Duration =
        if (command == "input") 7.seconds else 5.seconds

    private fun adbError(message: String?, fallback: String): DeviceError =
        DeviceError("adb_failed", message ?: fallback)

    private fun closeProcess(process: Process) {
        if (process.isAlive) process.destroyForcibly()
        closeStream(process.inputStream)
        closeStream(process.outputStream)
        closeStream(process.errorStream)
    }

    private fun closeStream(stream: Closeable) {
        try {
            stream.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }
}
