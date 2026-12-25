package com.zoffl.android.bot.chat

import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

suspend fun ProjectSession.sendText(text: String, images: List<ChatImage> = emptyList()) =
    send(ChatPrompt(text, images))

suspend fun ProjectSession.steerText(text: String, images: List<ChatImage> = emptyList()) =
    steer(ChatPrompt(text, images))

fun JsonObject.stringValue(key: String): String = getValue(key).jsonPrimitive.content

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationCommandsFixture(scheduler: TestCoroutineScheduler) {
    val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
    private val sent = mutableListOf<JsonObject>()
    var failDelivery = false
    var rejectCommands = false
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val device = DeviceTestOwners(dispatcher).deviceControl
    private var owner = ""
    private val worker = HostSessionKey(1L)
    private val host = mockk<AgentHostGateway> {
        coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
            owner = thirdArg()
            Result.Success(worker)
        }
        every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
        every { send(worker, any()) } answers {
            if (rejectCommands) Result.Failure("Pipe is closed")
            else {
                sent.add(secondArg<HostCommand<*>>().toJsonObject())
                if (failDelivery) {
                    events.trySend(Result.Failure("Pipe is closed"))
                }
                Result.Success(Unit)
            }
        }
        every { closeSession(worker) } answers { events.close(); Unit }
        coEvery { awaitClosed(worker) } returns Result.Success(Unit)
    }
    val session: ProjectSession = conversationSession(deviceControl = device, ioDispatcher = dispatcher, host = host)

    fun commands() = sent.toList()

    fun textMessage(role: String, text: String, id: String) = buildJsonObject {
        put("role", role)
        put("id", id)
        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
    }

    fun snapshot(
        messages: List<JsonObject> = emptyList(),
        historyCursor: String? = null,
        hasOlderMessages: Boolean = false,
        isStreaming: Boolean = false,
        isBusy: Boolean = false,
        activity: String = "idle",
        activityMessage: String = "",
    ) = buildJsonObject {
        put("type", "snapshot")
        putJsonObject("data") {
            put("messages", JsonArray(messages))
            if (historyCursor == null) put("historyCursor", JsonNull) else put("historyCursor", historyCursor)
            put("hasOlderMessages", hasOlderMessages)
            put("isStreaming", isStreaming)
            put("isBusy", isBusy)
            put("thinkingLevel", "off")
            put("activity", activity)
            put("activityMessage", activityMessage)
        }
    }

    fun response(id: String, command: String, success: Boolean, error: String? = null) = buildJsonObject {
        put("id", id)
        put("type", "response")
        put("command", command)
        put("success", success)
        if (error != null) put("error", error)
    }

    suspend fun publish(event: JsonObject) = events.send(Result.Success(event))

    suspend fun acknowledge(command: JsonObject) =
        acknowledge(command.getValue("id").jsonPrimitive.content, command.getValue("type").jsonPrimitive.content)

    suspend fun acknowledge(id: String, command: String) =
        events.send(Result.Success(response(id, command, true)))

    suspend fun ready() = publish(snapshot(historyCursor = "older-page", hasOlderMessages = true))

    suspend fun busy() = publish(snapshot(
        messages = listOf(textMessage("user", "Original instruction", "original-user")),
        isStreaming = true,
        isBusy = true,
        activity = "working",
        activityMessage = "Working",
    ))
}
