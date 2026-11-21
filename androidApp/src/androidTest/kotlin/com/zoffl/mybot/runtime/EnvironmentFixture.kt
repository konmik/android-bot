package com.zoffl.mybot.runtime

import android.app.Application
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.result.assertSuccess
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.koin.core.context.GlobalContext

fun agentEnvironment(app: Application): AgentHostGateway =
    AgentHostGateway(linuxProcesses(app), AgentStorage(app), GlobalContext.get().get(), Dispatchers.IO)

suspend fun readWorkerState(host: AgentHostGateway, worker: AgentWorkerId): SessionResponseData = coroutineScope {
    val request = UUID.randomUUID().toString()
    val response = async(start = CoroutineStart.UNDISPATCHED) {
        withTimeout(30_000) {
            host.conversationEvents(worker).first { it.assertSuccess().id == request }.assertSuccess()
        }
    }
    host.sendConversation(worker, SessionCommand(request, "get_state")).assertSuccess()
    val event = response.await()
    assertTrue(event.success)
    requireNotNull(event.data)
}

fun linuxProcesses(app: Application): LinuxProcesses {
    val storage = AgentStorage(app)
    return LinuxProcesses(app, storage, AgentInstaller(app, storage),
        GlobalContext.get().get(), GlobalContext.get().get(), AndroidProcessGroups(Dispatchers.IO), Dispatchers.IO)
}

suspend fun runGuestCommand(processes: LinuxProcesses, cwd: String, owner: String, command: String, timeout: Long): String =
    withContext(Dispatchers.IO) {
        withTimeout(timeout) {
            val process = processes.prepareShell(cwd, command, owner).assertSuccess()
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
