package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.conversationSession

import android.os.Bundle
import android.os.SystemClock
import android.content.Intent
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostRetentionId
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.MainActivity
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.getOrElse
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class StartupBenchmarkTest {
    @Test
    fun measureGatewayReadiness() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val runs = InstrumentationRegistry.getArguments().getString("runs")?.toInt() ?: 20
        require(runs > 0)
        val dependencies = GlobalContext.get()
        val deviceControl = dependencies.get<AndroidDeviceControl>()
        val storage = dependencies.get<AgentStorage>()
        val host = AgentHostGateway(dependencies.get<LinuxProcesses>(), storage, dependencies.get<AppDispatchers>())
        val samples = JSONArray()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            dependencies.get<ProviderModelsClient>().load().getOrElse { error(it) }
            instrumentation.waitForIdleSync()

            suspend fun measure(trial: Int, scenario: String, afterReady: suspend () -> Unit) {
                val id = UUID.randomUUID().toString()
                val sessionsDir = storage.sessionsDirectory()
                val directory = File(sessionsDir, id)
                assertEquals(sessionsDir.canonicalFile, directory.canonicalFile.parentFile)
                assertTrue(!directory.exists())
                val started = SystemClock.elapsedRealtimeNanos()
                val session = conversationSession(
                    origin = ConversationOrigin.OpenChat,
                    deviceControl = deviceControl,
                    host = host,
                    ioDispatcher = Dispatchers.IO,
                    savedId = id,
                )
                try {
                    session.open().getOrElse { error(it) }
                    val state = withTimeout(60_000) {
                        session.state.first { it.chat is ChatState.Ready || it.chat is ChatState.Failed }.chat
                    }
                    val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                    assertTrue((state as? ChatState.Failed)?.message ?: state.data.error?.toString(), state is ChatState.Ready)
                    assertNull(state.data.error)
                    assertTrue(state.data.messages.isEmpty())
                    assertNotNull(state.data.model)
                    val sample = JSONObject()
                        .put("trial", trial)
                        .put("scenario", scenario)
                        .put("elapsedMs", elapsedMs)
                        .put("success", true)
                    samples.put(sample)
                    instrumentation.sendStatus(0, Bundle().apply { putString("startupMetrics", sample.toString()) })
                    afterReady()
                } finally {
                    session.retire().getOrElse { error(it) }
                    assertEquals(sessionsDir.canonicalFile, directory.canonicalFile.parentFile)
                    if (directory.exists()) assertTrue(directory.deleteRecursively())
                }
            }

            for (trial in 1..runs) {
                var retained: HostRetentionId? = null
                try {
                    measure(trial, "cold_gateway_chat") { retained = host.retain().getOrElse { error(it) } }
                    measure(trial, "warm_gateway_chat") { }
                } finally {
                    retained?.let(host::release)
                }
            }
            val result = JSONObject().put("samples", samples).put("failures", 0)
            File(instrumentation.targetContext.cacheDir, "startup-gateway.json").writeText(result.toString(2))
            instrumentation.sendStatus(0, Bundle().apply { putString("startupMetrics", result.toString()) })
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
