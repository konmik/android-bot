package com.zoffl.android.bot.projects

import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.SessionLocation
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

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionTestFixture(
    scheduler: TestCoroutineScheduler,
    closeResult: Result<Unit, String> = Result.Success(Unit),
    private val finishStartupAutomatically: Boolean = true,
    origin: ConversationOrigin = ConversationOrigin.Scheduled,
    cwd: String = "/workspace",
    store: ProjectStore = mockk { coEvery { readInstructions(any()) } returns Result.Success(null) },
) {
    val requests = mutableListOf<JsonObject>()
    val commands get() = requests.map { it.getValue("type").jsonPrimitive.content }
    val policies = mutableListOf<DisplayPolicy>()
    var failedCommand: String? = null
    var holdClearReply = false
    var onCommandDispatched: (String) -> Unit = {}
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val workers = linkedMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
    private val owners = mutableMapOf<HostSessionKey, String>()
    private val device = DeviceTestOwners(dispatcher).deviceControl
    private var nextKey = 0L
    private val host = mockk<AgentHostGateway> {
        coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
            policies.add(arg(3))
            val worker = HostSessionKey(++nextKey)
            workers[worker] = Channel(Channel.UNLIMITED)
            owners[worker] = thirdArg()
            if (finishStartupAutomatically) event(snapshot(), worker)
            Result.Success(worker)
        }
        every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
        every { send(any(), any()) } answers {
            val command = secondArg<HostCommand<*>>().toJsonObject()
            val type = command.getValue("type").jsonPrimitive.content
            requests.add(command)
            if (type == failedCommand) return@answers Result.Failure("Could not send $type")
            val worker = firstArg<HostSessionKey>()
            when (type) {
                "clear" -> if (!holdClearReply) {
                    event(snapshot(), worker)
                    respond(worker, command)
                }
                "prompt", "steer" -> respond(worker, command)
            }
            if (type == "prompt") {
                event(snapshot(isBusy = true, activity = "working"), worker)
            }
            onCommandDispatched(type)
            Result.Success(Unit)
        }
        every { closeSession(any()) } answers { workers.getValue(firstArg()).close(); Unit }
        coEvery { awaitClosed(any()) } coAnswers {
            owners.remove(firstArg<HostSessionKey>())
            closeResult
        }
    }
    val session = ProjectSession(host, device, store, mockDispatchers(dispatcher), SessionLocation("session", cwd, origin))

    fun textMessage(role: String, text: String, id: String? = null) = buildJsonObject {
        put("role", role)
        if (id != null) put("id", id)
        putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
    }

    fun snapshot(
        messages: List<JsonObject> = emptyList(),
        historyCursor: String? = null,
        hasOlderMessages: Boolean = false,
        isBusy: Boolean = false,
        activity: String = "idle",
        modelName: String? = null,
    ) = buildJsonObject {
        put("type", "snapshot")
        putJsonObject("data") {
            put("messages", JsonArray(messages))
            if (historyCursor == null) put("historyCursor", JsonNull) else put("historyCursor", historyCursor)
            put("hasOlderMessages", hasOlderMessages)
            put("isStreaming", false)
            put("isBusy", isBusy)
            put("thinkingLevel", "off")
            put("activity", activity)
            put("activityMessage", "")
            if (modelName != null) put("modelName", modelName)
        }
    }

    fun ready(frame: JsonObject = snapshot()) = event(frame)

    fun reply(type: String) = respond(workers.keys.last(), requests.last { it.getValue("type").jsonPrimitive.content == type })

    private fun respond(worker: HostSessionKey, command: JsonObject) = event(buildJsonObject {
        put("id", command.getValue("id").jsonPrimitive.content)
        put("type", "response")
        put("command", command.getValue("type").jsonPrimitive.content)
        put("success", true)
    }, worker)

    fun fail(message: String) {
        check(workers.values.last().trySend(Result.Failure(message)).isSuccess)
    }

    fun event(frame: JsonObject, worker: HostSessionKey = workers.keys.last()) {
        check(workers.getValue(worker).trySend(Result.Success(frame)).isSuccess)
    }
}
