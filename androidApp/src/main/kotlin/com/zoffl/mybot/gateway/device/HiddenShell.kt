package com.zoffl.mybot.gateway.device

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException
import java.io.IOException
import com.zoffl.mybot.result.Result

object HiddenShell {
    fun command(vararg args: String): Result<String, DeviceError> {
        val process = try { ProcessBuilder(*args).redirectErrorStream(true).start() }
        catch (error: Exception) { return Result.Failure(DeviceError("adb_failed", error.message ?: "Could not start ADB command.")) }
        val output = FutureTask {
            val result = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (result.length < 65536) result.append(line).append('\n')
                }
            }
            result.toString()
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(if (args.isNotEmpty() && args[0] == "input") 7 else 5)
            Thread(output, "mybot-shell-output").apply { isDaemon = true; start() }
            if (!process.waitFor(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) return Result.Failure(DeviceError("adb_failed", "ADB command timed out."))
            val result = output.get(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
            if (process.exitValue() != 0) return Result.Failure(DeviceError("adb_failed", result))
            return Result.Success(result)
        } catch (_: TimeoutException) {
            return Result.Failure(DeviceError("adb_failed", "ADB command timed out."))
        } catch (error: Exception) {
            return Result.Failure(DeviceError("adb_failed", error.message ?: "ADB command failed."))
        } finally {
            if (process.isAlive) process.destroyForcibly()
            output.cancel(true)
            try { process.inputStream.close() } catch (_: IOException) { }
        }
    }
}
