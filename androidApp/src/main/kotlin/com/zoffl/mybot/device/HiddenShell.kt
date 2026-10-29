package com.zoffl.mybot.device

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import com.zoffl.mybot.result.Result

object HiddenShell {
    fun command(vararg args: String): Result<String, DeviceError> {
        val process = try { ProcessBuilder(*args).redirectErrorStream(true).start() }
        catch (error: Exception) { return Result.Failure(DeviceError("adb_failed", error.message ?: "Could not start ADB command.")) }
        try {
            if (!process.waitFor(if (args.isNotEmpty() && args[0] == "input") 7 else 5, TimeUnit.SECONDS)) return Result.Failure(DeviceError("adb_failed", "ADB command timed out."))
            val result = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (result.length >= 65536) break
                    result.append(line).append('\n')
                }
            }
            if (process.exitValue() != 0) return Result.Failure(DeviceError("adb_failed", result.toString()))
            return Result.Success(result.toString())
        } catch (error: Exception) {
            return Result.Failure(DeviceError("adb_failed", error.message ?: "ADB command failed."))
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
}
