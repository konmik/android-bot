package com.zoffl.mybot.gateway.runtime

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

fun agentProcessGroup(process: Process): Result<Int, String> = captureResult({ it.message ?: "Could not identify the agent process group." }) {
    val pid = Regex("pid=(\\d+)").find(process.toString())?.groupValues?.get(1)?.toInt()
        ?: return Result.Failure("Could not identify the agent process.")
    if (pid <= 0) return Result.Failure("Invalid agent process identity.")
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    var confirmed = false
    while (!confirmed) {
        val status = captureResult({ it.message ?: "Could not read the agent process identity." }) {
            String(Files.readAllBytes(Paths.get("/proc/$pid/stat")), Charsets.UTF_8).substringAfterLast(") ").split(' ')
        }
        val fields = when (status) {
            is Result.Success -> status.value
            is Result.Failure -> {
                if (!process.isAlive && !signalGroup(pid, 0).getOrElse { return Result.Failure(it) }) return Result.Success(pid)
                return status
            }
        }
        confirmed = fields[2].toInt() == pid && fields[3].toInt() == pid
        if (!confirmed) {
            if (System.nanoTime() >= deadline) return Result.Failure("Could not confirm the agent process group.")
            Thread.sleep(1)
        }
    }
    pid
}

fun stopAgentProcess(process: Process): Result<Unit, String> {
    val group = agentProcessGroup(process).getOrElse { return Result.Failure(it) }
    return stopAgentProcess(process, group)
}

fun stopAgentProcess(process: Process, group: Int): Result<Unit, String> = captureResult({ it.message ?: "Could not stop the agent process." }) {
    if (group <= 0) return Result.Failure("Invalid agent process group.")
    try {
        signalGroup(group, OsConstants.SIGTERM).getOrElse { return Result.Failure(it) }
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
        }
        signalGroup(group, OsConstants.SIGKILL).getOrElse { return Result.Failure(it) }
        process.waitFor()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (signalGroup(group, 0).getOrElse { return Result.Failure(it) }) {
            if (System.nanoTime() >= deadline) return Result.Failure("The agent process group did not stop.")
            Thread.sleep(10)
        }
    } finally {
        try { process.inputStream.close() } catch (_: IOException) { }
        try { process.errorStream.close() } catch (_: IOException) { }
        try { process.outputStream.close() } catch (_: IOException) { }
    }
}

private fun signalGroup(group: Int, signal: Int): Result<Boolean, String> = try {
    Os.kill(-group, signal)
    Result.Success(true)
} catch (error: ErrnoException) {
    if (error.errno == OsConstants.ESRCH) Result.Success(false)
    else Result.Failure(error.message ?: "Could not signal the agent process group.")
}
