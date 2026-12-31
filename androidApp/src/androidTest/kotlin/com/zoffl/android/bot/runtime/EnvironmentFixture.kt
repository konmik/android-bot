package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.runtime.SessionSnapshot
import com.zoffl.android.bot.gateway.runtime.decodeSessionHostEvent
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.koin.core.context.GlobalContext

fun agentEnvironment(app: Application): AgentHostGateway =
    AgentHostGateway(linuxProcesses(app), AgentStorage(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))

suspend fun awaitWorkerSnapshot(host: AgentHostGateway, worker: HostSessionKey): SessionSnapshot = withTimeout(30_000) {
    val snapshot = host.events(worker).first { decodeSessionHostEvent(it.assertSuccess()).assertSuccess() is DecodedWireEvent.Snapshot }.assertSuccess()
    (decodeSessionHostEvent(snapshot).assertSuccess() as DecodedWireEvent.Snapshot).snapshot
}

fun linuxProcesses(app: Application): LinuxProcesses {
    val storage = AgentStorage(app, mockDispatchers(Dispatchers.IO))
    return LinuxProcesses(app, storage, AgentInstaller(app, storage, mockDispatchers(Dispatchers.IO)),
        AndroidProcessGroups(mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))
}

suspend fun runGuestCommand(processes: LinuxProcesses, cwd: String, owner: String, command: String, timeout: Long): String =
    withContext(Dispatchers.IO) {
        withTimeout(timeout) {
            val policy = GlobalContext.get().get<AndroidDeviceControl>().ownerContext(owner).assertSuccess().policy
            val output = processes.runShell(cwd, command, owner, policy, 65536).assertSuccess()
            assertEquals(output.output + output.errors, 0, output.exitCode)
            output.output.trim()
        }
    }

fun nodeCommand(script: String, session: String): String {
    val quoted = script.replace("'", "'\"'\"'")
    return "export PI_CODING_AGENT_DIR=/sessions/$session; mkdir -p \"\$PI_CODING_AGENT_DIR\" && exec node --input-type=module --eval '$quoted'"
}
