package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.isSnapshot
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.koin.core.context.GlobalContext

fun agentEnvironment(app: Application): AgentHostGateway =
    AgentHostGateway(linuxProcesses(app), AgentStorage(app), Dispatchers.IO)

suspend fun awaitWorkerSnapshot(host: AgentHostGateway, worker: AgentSessionId): SessionResponseData = withTimeout(30_000) {
    val snapshot = host.events(worker).first { decodeSessionEvent(it.assertSuccess()).assertSuccess().isSnapshot }.assertSuccess()
    requireNotNull(decodeSessionEvent(snapshot).assertSuccess().data)
}

fun linuxProcesses(app: Application): LinuxProcesses {
    val storage = AgentStorage(app)
    return LinuxProcesses(app, storage, AgentInstaller(app, storage),
        AndroidProcessGroups(Dispatchers.IO), Dispatchers.IO)
}

suspend fun runGuestCommand(processes: LinuxProcesses, cwd: String, owner: String, command: String, timeout: Long): String =
    withContext(Dispatchers.IO) {
        withTimeout(timeout) {
            val policy = GlobalContext.get().get<AndroidDeviceControl>().displayPolicy(owner).assertSuccess()
            val process = processes.prepareShell(cwd, command, owner, policy).assertSuccess()
            try {
                processes.start(process, closeInput = true).assertSuccess()
                val output = processes.collect(process, 65536).assertSuccess()
                assertEquals(output.output + output.errors, 0, output.exitCode)
                output.output.trim()
            } finally {
                processes.release(process).assertSuccess()
            }
        }
    }

fun nodeCommand(script: String, session: String): String {
    val quoted = script.replace("'", "'\"'\"'")
    return "export PI_CODING_AGENT_DIR=/sessions/$session; mkdir -p \"\$PI_CODING_AGENT_DIR\" && exec node --input-type=module --eval '$quoted'"
}
