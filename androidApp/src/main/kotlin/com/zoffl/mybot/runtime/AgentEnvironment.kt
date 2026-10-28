package com.zoffl.mybot.runtime

import com.zoffl.mybot.device.DeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.system.Os
import android.system.OsConstants
import java.util.concurrent.TimeUnit


internal class AgentEnvironment(private val storage: AgentStorage, private val runtimes: AgentRuntimePool) {
    suspend fun open(directory: File?, sessionId: String, deviceOwner: String, linuxDirectory: String? = null): AgentConnection = withContext(Dispatchers.IO) {
        val workspace = linuxDirectory ?: if (directory == null) "/workspace" else "/projects/${directory.name}"
        require(UUID.fromString(sessionId).toString() == sessionId) { "Invalid conversation ID." }
        runtimes.use(sessionId) { runtime ->
            try {
                val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
                check(working.isDirectory || working.mkdirs()) { "Could not create the workspace." }
                val session = File(storage.sessions, sessionId)
                check(session.isDirectory || session.mkdirs()) { "Could not create the session." }
                runtime.open(sessionId, workspace, deviceOwner, DeviceControl.displayPolicy(deviceOwner))
            } catch (error: Exception) {
                runtime.closeIfUnused()
                throw error
            }
        }
    }

    suspend fun openSettings(sessionId: String, deviceOwner: String, cwd: String = "/workspace"): AgentConnection = withContext(Dispatchers.IO) {
        runtimes.use { runtime ->
            try {
                runtime.open(sessionId, cwd, deviceOwner, DeviceControl.displayPolicy(deviceOwner), settings = true)
            } catch (error: Exception) { runtime.closeIfUnused(); throw error }
        }
    }

}

internal fun stopAgentProcess(child: Process) {
    if (child.isAlive) {
        val pid = Regex("pid=(\\d+)").find(child.toString())?.groupValues?.get(1)?.toInt()
        if (pid != null) runCatching {
            val group = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[2].toInt()
            if (group == pid) Os.kill(-group, OsConstants.SIGKILL)
        }
        if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
    }
    child.destroy()
}