package com.zoffl.mybot.runtime

import com.zoffl.mybot.fixtures.conversationSession

import android.os.Bundle
import android.os.SystemClock
import android.content.Intent
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntimePool
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentRuntimeFactory
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.getOrElse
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
        val reservations = dependencies.get<AgentRuntimeReservations>()
        val storage = dependencies.get<AgentStorage>()
        val runtimes = AgentRuntimePool(dependencies.get<AgentProcessLauncher>(), dependencies.get<AgentRuntimeFactory>(), reservations, Dispatchers.IO)
        val environment = AgentEnvironment(storage, runtimes, deviceControl, Dispatchers.IO)
        val samples = JSONArray()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            dependencies.get<ProviderModelsClient>().load().getOrElse { error(it) }
            instrumentation.waitForIdleSync()

            suspend fun measure(trial: Int, scenario: String, afterReady: suspend () -> Unit) {
                val id = UUID.randomUUID().toString()
                val directory = File(storage.sessions, id)
                assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
                assertTrue(!directory.exists())
                val started = SystemClock.elapsedRealtimeNanos()
                val session = conversationSession(
                    origin = ConversationOrigin.OpenChat,
                    deviceControl = deviceControl,
                    reservations = reservations,
                    ioDispatcher = Dispatchers.IO,
                    openConnection = { owner -> environment.open(null, id, owner) },
                )
                try {
                    val state = withTimeout(60_000) {
                        session.state.first { it.chat.phase == ChatPhase.Ready || it.chat.phase == ChatPhase.Failed }.chat
                    }
                    val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                    assertEquals(state.error, ChatPhase.Ready, state.phase)
                    assertNull(state.error)
                    assertTrue(state.messages.isEmpty())
                    assertNotNull(state.model)
                    val sample = JSONObject()
                        .put("trial", trial)
                        .put("scenario", scenario)
                        .put("elapsedMs", elapsedMs)
                        .put("success", true)
                    samples.put(sample)
                    instrumentation.sendStatus(0, Bundle().apply { putString("startupMetrics", sample.toString()) })
                    afterReady()
                } finally {
                    session.close()
                    session.awaitClosed(id).getOrElse { error(it) }
                    assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
                    if (directory.exists()) assertTrue(directory.deleteRecursively())
                }
            }

            for (trial in 1..runs) {
                var retained: AutoCloseable? = null
                try {
                    measure(trial, "cold_gateway_chat") { retained = runtimes.retain().getOrElse { error(it) } }
                    measure(trial, "warm_gateway_chat") { }
                } finally {
                    retained?.close()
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
