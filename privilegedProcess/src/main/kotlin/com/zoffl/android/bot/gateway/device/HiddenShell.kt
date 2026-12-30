package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.closeQuietly
import com.zoffl.android.bot.util.runQuietly
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class HiddenShell(private val dispatchers: AppDispatchers) {
    suspend fun run(vararg args: String): Result<String, DeviceError> = withContext(dispatchers.io) {
        currentCoroutineContext().ensureActive()
        when (val started = startProcess(coroutineContext, args)) {
            is Result.Failure -> started
            is Result.Success -> awaitProcess(started.value, commandTimeout(args))
        }
    }

    private fun startProcess(context: CoroutineContext, args: Array<out String>): Result<Process, DeviceError> = try {
        Result.Success(ProcessBuilder(*args).redirectErrorStream(true).start())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        context.ensureActive()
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
        currentCoroutineContext().ensureActive()
        Result.Failure(adbError(error.message, "ADB command failed."))
    } finally {
        closeProcess(process)
    }

    private suspend fun collectProcessOutput(process: Process): Result<String, DeviceError> = coroutineScope {
        val cancellationHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) destroyProcessQuietly(process)
        }
        try {
            val result = StringBuilder()
            val output = launch { readProcessOutput(process, result) }
            val code = process.waitFor()
            output.join()
            currentCoroutineContext().ensureActive()
            toCommandResult(code, result.toString())
        } finally {
            cancellationHandle?.dispose()
        }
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

    private fun toCommandResult(exitCode: Int, output: String): Result<String, DeviceError> =
        if (exitCode != 0) Result.Failure(DeviceError("adb_failed", output)) else Result.Success(output)

    private fun commandTimeout(args: Array<out String>): Duration {
        if (args.isEmpty()) return 5.seconds
        return timeoutForCommand(args[0])
    }

    private fun timeoutForCommand(command: String): Duration =
        if (command == "input") 7.seconds else 5.seconds

    private fun adbError(message: String?, fallback: String): DeviceError =
        DeviceError("adb_failed", message ?: fallback)

    private fun destroyProcessQuietly(process: Process) = runQuietly {
        if (process.isAlive) process.destroyForcibly()
    }

    private fun closeProcess(process: Process) {
        destroyProcessQuietly(process)
        process.inputStream.closeQuietly()
        process.outputStream.closeQuietly()
        process.errorStream.closeQuietly()
    }
}
