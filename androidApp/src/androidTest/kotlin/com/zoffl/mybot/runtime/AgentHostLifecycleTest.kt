package com.zoffl.mybot.runtime

import androidx.test.filters.LargeTest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import io.mockk.coVerify
import io.mockk.spyk
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentHostLifecycleTest {
    @Test
    fun concurrentConversationsReuseRetainedHostAndRestartAfterRelease() = runBlocking {
        val dependencies = GlobalContext.get()
        val launcher = spyk(dependencies.get<AgentProcessLauncher>())
        val storage = dependencies.get<AgentStorage>()
        val device = dependencies.get<AndroidDeviceControl>()
        val host = AgentHostGateway(launcher, storage, device, Dispatchers.IO)
        val firstId = UUID.randomUUID().toString()
        val secondId = UUID.randomUUID().toString()
        val workers = mutableListOf<AgentWorkerId>()
        var retention = host.retain().assertSuccess()
        try {
            val first = host.open(firstId, "/workspace", device.register(DisplayPolicy.VirtualOnly)).assertSuccess().also(workers::add)
            val second = host.open(secondId, "/workspace", device.register(DisplayPolicy.VirtualOnly)).assertSuccess().also(workers::add)
            val firstState = async { readWorkerState(host, first) }
            val secondState = async { readWorkerState(host, second) }
            assertTrue(firstState.await().messages.isEmpty())
            assertTrue(secondState.await().messages.isEmpty())
            val duplicateOwner = device.register(DisplayPolicy.VirtualOnly)
            try { host.open(firstId, "/workspace", duplicateOwner).assertFailure() }
            finally { device.unregister(duplicateOwner).join() }
            host.close(first)
            host.close(first)
            withTimeout(30_000) { host.awaitClosed(first).assertSuccess() }
            workers.remove(first)
            assertFalse(readWorkerState(host, second).isBusy)
            val reopened = host.open(firstId, "/workspace", device.register(DisplayPolicy.VirtualOnly)).assertSuccess().also(workers::add)
            assertNotEquals(first, reopened)
            assertTrue(readWorkerState(host, reopened).messages.isEmpty())
            for (worker in workers.toList()) {
                host.close(worker)
                withTimeout(30_000) { host.awaitClosed(worker).assertSuccess() }
                workers.remove(worker)
            }
            val afterUnload = host.open(firstId, "/workspace", device.register(DisplayPolicy.VirtualOnly)).assertSuccess().also(workers::add)
            assertTrue(readWorkerState(host, afterUnload).messages.isEmpty())
            coVerify(exactly = 1) { launcher.launch(any(), any(), any(), any(), any()) }
            host.close(afterUnload)
            withTimeout(30_000) { host.awaitClosed(afterUnload).assertSuccess() }
            workers.remove(afterUnload)
            host.release(retention)
            retention = withTimeout(30_000) { host.retain().assertSuccess() }
            val afterRestart = host.open(firstId, "/workspace", device.register(DisplayPolicy.VirtualOnly)).assertSuccess().also(workers::add)
            assertTrue(readWorkerState(host, afterRestart).messages.isEmpty())
            coVerify(exactly = 2) { launcher.launch(any(), any(), any(), any(), any()) }
        } finally {
            withContext(NonCancellable) {
                for (worker in workers) {
                    host.close(worker)
                    withTimeout(30_000) { host.awaitClosed(worker).assertSuccess() }
                }
                host.release(retention)
                for (id in listOf(firstId, secondId)) {
                    val directory = File(storage.sessions, id)
                    assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
                    directory.deleteRecursively()
                }
            }
        }
    }
}

suspend fun readWorkerState(host: AgentHostGateway, worker: AgentWorkerId): SessionResponseData = coroutineScope {
    val request = UUID.randomUUID().toString()
    val response = async(start = CoroutineStart.UNDISPATCHED) {
        host.events(worker).first { event -> event["type"]?.jsonPrimitive?.content == "fatal" || event["id"]?.jsonPrimitive?.content == request }
    }
    host.send(worker, buildJsonObject { put("type", "get_state"); put("id", request) }).assertSuccess()
    val event = withTimeout(30_000) { response.await() }.let { decodeSessionEvent(it.toString()).assertSuccess() }
    assertEquals(event.error, "response", event.type)
    assertTrue(event.success)
    checkNotNull(event.data)
}
