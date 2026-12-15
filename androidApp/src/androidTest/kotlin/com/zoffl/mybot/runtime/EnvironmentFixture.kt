package com.zoffl.mybot.runtime

import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.DecodedWireEvent
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.SessionSnapshot
import com.zoffl.mybot.gateway.runtime.decodeSessionWireEvent
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.koin.core.context.GlobalContext

fun agentEnvironment(app: Application): AgentHostGateway =
    AgentHostGateway(linuxProcesses(app), AgentStorage(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))

suspend fun awaitWorkerSnapshot(host: AgentHostGateway, worker: HostSessionKey): SessionSnapshot = withTimeout(30_000) {
    val snapshot = host.events(worker).first { decodeSessionWireEvent(it.assertSuccess()).assertSuccess() is DecodedWireEvent.Snapshot }.assertSuccess()
    (decodeSessionWireEvent(snapshot).assertSuccess() as DecodedWireEvent.Snapshot).snapshot
}

fun linuxProcesses(app: Application): LinuxProcesses {
    val storage = AgentStorage(app, mockDispatchers(Dispatchers.IO))
    return LinuxProcesses(app, storage, AgentInstaller(app, storage, mockDispatchers(Dispatchers.IO)),
        AndroidProcessGroups(mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))
}

suspend fun runGuestCommand(processes: LinuxProcesses, cwd: String, owner: String, command: String, timeout: Long): String =
    withContext(Dispatchers.IO) {
        withTimeout(timeout) {
            val policy = GlobalContext.get().get<AndroidDeviceControl>().displayPolicy(owner).assertSuccess()
            val output = processes.runShell(cwd, command, owner, policy, 65536).assertSuccess()
            assertEquals(output.output + output.errors, 0, output.exitCode)
            output.output.trim()
        }
    }

fun nodeCommand(script: String, session: String): String {
    val quoted = script.replace("'", "'\"'\"'")
    return "export PI_CODING_AGENT_DIR=/sessions/$session; mkdir -p \"\$PI_CODING_AGENT_DIR\" && exec node --input-type=module --eval '$quoted'"
}
