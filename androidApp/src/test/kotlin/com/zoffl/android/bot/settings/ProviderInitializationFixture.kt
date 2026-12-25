package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals

fun assertProviderPartial(client: ProviderTestClient): ProviderSetupState =
    assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state

fun assertProviderPartialCatalog(client: ProviderTestClient): ProviderCatalog =
    assertIs<ProviderSetupState.NeedsDefault>(assertProviderPartial(client)).catalog

fun assertProviderPartialError(client: ProviderTestClient): UiText =
    assertIs<ProviderSetupState.Failed>(assertProviderPartial(client)).error

fun assertProviderReady(client: ProviderTestClient): ProviderSessionState =
    assertIs<Readiness.Ready<ProviderSessionState>>(client.state.value).state

class ProviderInitializationTransport(private val ioDispatcher: CoroutineDispatcher) : Closeable {
    private val deviceControl = testDeviceControl(ioDispatcher)
    @Volatile private var loginId: String? = null
    private val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
    val commands = Channel<JsonObject>(Channel.UNLIMITED)
    val connections = AtomicInteger()
    val closures = AtomicInteger()
    var onAuthResponse: (() -> Result<Unit, String>)? = null
    private var nextKey = 0L

    fun client(
        context: suspend () -> Result<ProviderContext, String> = { Result.Success(ProviderContext()) },
    ): ProviderTestClient {
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                connections.incrementAndGet()
                var resourceClosed = false
                val worker = HostSessionKey(++nextKey)
                every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
                every { send(worker, any()) } answers {
                    val frame = secondArg<HostCommand<*>>().toJsonObject()
                    val type = frame["type"]?.jsonPrimitive?.content
                    if (type == "login") loginId = frame.getValue("id").jsonPrimitive.content
                    check(commands.trySend(frame).isSuccess)
                    if (type == "auth_response") onAuthResponse?.invoke() ?: Result.Success(Unit)
                    else Result.Success(Unit)
                }
                every { closeSession(worker) } answers {
                    if (!resourceClosed) {
                        resourceClosed = true
                        closures.incrementAndGet()
                        events.close()
                    }
                    Unit
                }
                coEvery { awaitClosed(worker) } returns Result.Success(Unit)
                Result.Success(worker)
            }
        }
        return ProviderTestClient(
            context,
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(ioDispatcher)),
        )
    }

    suspend fun command(type: String? = null): JsonObject {
        while (true) {
            val command = commands.receive()
            if (type == null || command.getValue("type").jsonPrimitive.content == type) return command
            assertEquals("cancel_auth", command.getValue("type").jsonPrimitive.content)
        }
    }

    fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
        put("type", "response")
        put("id", command.getValue("id").jsonPrimitive.content)
        put("success", true)
        put("data", catalog.toWireJson())
    })

    fun fail(command: JsonObject, message: String) = event(buildJsonObject {
        put("type", "response")
        put("id", command.getValue("id").jsonPrimitive.content)
        put("success", false)
        put("error", message)
    })

    fun fatal(message: String) = event(buildJsonObject {
        put("type", "fatal")
        put("error", message)
    })

    fun catalog(catalog: ProviderCatalog) = event(buildJsonObject {
        put("type", "catalog")
        put("data", catalog.toWireJson())
    })

    fun prompt(id: String, prompt: AuthPrompt) = event(buildJsonObject {
        put("type", "auth_prompt")
        put("prompt", prompt.toWireJson(id))
    })

    fun lateAuthentication(requestId: String, promptId: String, prompt: AuthPrompt) {
        event(buildJsonObject {
            put("type", "auth_prompt")
            put("requestId", requestId)
            put("prompt", prompt.toWireJson(promptId))
        })
        event(buildJsonObject {
            put("type", "auth_event")
            put("requestId", requestId)
            put("event", buildJsonObject { put("url", "https://previous.example"); put("message", "Previous login") })
        })
    }

    fun progress(requestId: String, message: String) = event(buildJsonObject {
        put("type", "auth_event")
        put("requestId", requestId)
        put("event", buildJsonObject { put("message", message) })
    })

    private fun event(value: JsonObject) {
        val tagged = if (value["type"]?.jsonPrimitive?.content?.startsWith("auth_") == true && "requestId" !in value)
            JsonObject(value + ("requestId" to JsonPrimitive(requireNotNull(loginId)))) else value
        check(events.trySend(Result.Success(tagged)).isSuccess)
    }

    override fun close() { events.close(); commands.close() }
}
