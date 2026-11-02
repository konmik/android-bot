package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.mapFailure
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import android.system.Os
import android.system.OsConstants
import java.util.concurrent.TimeUnit


class AgentEnvironment(private val storage: AgentStorage, private val runtimes: AgentRuntimePool, private val deviceControl: AndroidDeviceControl, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun open(directory: File?, sessionId: String, deviceOwner: String, linuxDirectory: String? = null): Result<AgentConnection, String> = withContext(ioDispatcher) {
        val valid = captureResult("Invalid conversation ID.") { UUID.fromString(sessionId).toString() == sessionId }.getOrElse { return@withContext Result.Failure(it) }
        if (!valid) return@withContext Result.Failure("Invalid conversation ID.")
        val workspace = linuxDirectory ?: if (directory == null) "/workspace" else "/projects/${directory.name}"
        runtimes.use(sessionId) { runtime ->
            val prepared = captureResult({ it.message ?: "Could not create the session." }) {
                val working = if (directory == null) storage.workspace else File(storage.projects, directory.name)
                if (!working.isDirectory && !working.mkdirs()) return@use Result.Failure("Could not create the workspace.")
                val session = File(storage.sessions, sessionId)
                if (!session.isDirectory && !session.mkdirs()) return@use Result.Failure("Could not create the session.")
            }
            val policy = deviceControl.displayPolicy(deviceOwner).mapFailure { it.message }
            if (prepared is Result.Failure) prepared else runtime.open(sessionId, workspace, deviceOwner, policy.getOrElse { return@use Result.Failure(it) })
        }
    }

    suspend fun openSettings(sessionId: String, deviceOwner: String, cwd: String = "/workspace"): Result<AgentConnection, String> = withContext(ioDispatcher) {
        runtimes.use { runtime ->
            val policy = deviceControl.displayPolicy(deviceOwner).mapFailure { it.message }.getOrElse { return@use Result.Failure(it) }
            runtime.open(sessionId, cwd, deviceOwner, policy, settings = true)
        }
    }

}

fun stopAgentProcess(child: Process) {
    if (child.isAlive) {
        val pid = Regex("pid=(\\d+)").find(child.toString())?.groupValues?.get(1)?.toInt()
        if (pid != null) captureResult({ it.message ?: "Could not stop the agent process group." }) {
            val group = File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')[2].toInt()
            if (group == pid) Os.kill(-group, OsConstants.SIGKILL)
        }.getOrElse { }
        if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
    }
    child.destroy()
}
