package com.zoffl.mybot.gateway.runtime

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.util.concurrent.TimeUnit

fun stopAgentProcess(process: Process) {
    val group = process.pid().toInt()
    try {
        signalGroup(group, OsConstants.SIGTERM)
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor()
            }
        }
        signalGroup(group, OsConstants.SIGKILL)
        while (signalGroup(group, 0)) Thread.sleep(10)
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}

private fun signalGroup(group: Int, signal: Int): Boolean = try {
    Os.kill(-group, signal)
    true
} catch (error: ErrnoException) {
    if (error.errno != OsConstants.ESRCH) throw error
    false
}
