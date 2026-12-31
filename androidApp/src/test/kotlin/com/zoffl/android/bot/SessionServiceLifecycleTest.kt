package com.zoffl.android.bot

import android.app.Application
import android.content.Intent
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostRetentionId
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.SessionNotificationTracker
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.device.VirtualScreenSettingsState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.map
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionServiceLifecycleTest {
    @Test
    fun serviceRecreationUnloadsWorkersAndKeepsProjectContextsUsable() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val workers = mutableMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
        val owners = mutableMapOf<HostSessionKey, String>()
        val device = DeviceTestOwners(dispatcher).deviceControl
        val snapshot = appJson.parseToJsonElement(
            """{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[{"type":"text","text":"Saved response"}],"id":"saved"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""",
        ).jsonObject
        val retention = HostRetentionId(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { retain() } returns Result.Success(retention)
            every { release(any()) } returns Unit
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                val id = HostSessionKey(workers.size.toLong() + 1L)
                val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
                workers[id] = events
                owners[id] = thirdArg()
                check(events.trySend(Result.Success(snapshot)).isSuccess)
                Result.Success(id)
            }
            every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
            every { closeSession(any()) } answers { workers.getValue(firstArg()).close().let {} }
            coEvery { awaitClosed(any()) } coAnswers {
                owners.remove(firstArg<HostSessionKey>())
                Result.Success(Unit)
            }
        }
        val lock = ProjectLock(mockDispatchers())
        val store = ProjectStore(app, storage, mockDispatchers(dispatcher))
        val registry = ProjectSessionRegistry(host, device, store, mockDispatchers(dispatcher), lock, AppVisibility(mockDispatchers(dispatcher)))
        val chats = ProjectChats(store, lock, registry, mockk(), mockDispatchers(dispatcher))
        val providersState = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val providers = mockk<ProviderModelsClient> {
            every { state } returns providersState
            coEvery { load() } returns Result.Success(Unit)
        }
        val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { start() } returns false
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            every { state } returns MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Loaded(alwaysOn = false))
            coEvery { ensureLoaded() } returns Result.Success(Unit)
        }
        val socketRetention = DeviceSocketRetentionId("socket-1")
        val socketGateway = mockk<DeviceSocketGateway> {
            coEvery { retain() } returns Result.Success(socketRetention)
            coEvery { release(any()) } just Runs
        }
        val tracker = SessionNotificationTracker(chats, providers, device, AppVisibility(mockDispatchers()), mockDispatchers(StandardTestDispatcher(testScheduler)))
        val original = ServiceController.of(SessionService(chats, providers, credentials, device, setup, virtualScreenSettings, host, socketGateway, tracker, mockDispatchers(dispatcher, Dispatchers.Main.immediate), mockCrashReporter()), Intent())
        var originalDestroyed = false
        var recreated: ServiceController<SessionService>? = null
        try {
            original.create()
            runCurrent()
            assertEquals(0, workers.size)
            chats.select(null).assertSuccess()
            val cwd = chats.state.value.chat.data.cwd!!
            val context = registry.context(cwd).assertSuccess()
            assertEquals("Saved response", chatMessageText(chats.state.value.chat.data.messages.single()))
            original.destroy()
            originalDestroyed = true
            runCurrent()
            val firstWorker = workers.keys.first()
            coVerify(exactly = 1) { host.awaitClosed(firstWorker) }
            verify(exactly = 1) { host.release(retention) }
            coVerify(exactly = 1) { socketGateway.release(socketRetention) }
            assertSame(context, registry.context(cwd).assertSuccess())
            assertEquals("Saved response", chatMessageText(chats.state.value.chat.data.messages.single()))
            recreated = ServiceController.of(SessionService(chats, providers, credentials, device, setup, virtualScreenSettings, host, socketGateway, tracker, mockDispatchers(dispatcher, Dispatchers.Main.immediate), mockCrashReporter()), Intent())
            recreated.create()
            runCurrent()
            chats.providerContext().assertSuccess()
            coVerify(exactly = 2) { host.retain() }
            coVerify(exactly = 2) { socketGateway.retain() }
            assertEquals(1, workers.size)
            chats.select(null).assertSuccess()
            assertEquals(2, workers.size)
            assertSame(context, registry.context(cwd).assertSuccess())
        } finally {
            if (!originalDestroyed) original.destroy()
            recreated?.destroy()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun scheduledTurnAndSelectionRunAfterSessionServiceDestructionWithoutRecreation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val workers = mutableMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
        val owners = mutableMapOf<HostSessionKey, String>()
        val device = DeviceTestOwners(dispatcher).deviceControl
        fun snapshot(
            messages: List<JsonObject> = emptyList(),
            isBusy: Boolean = false,
            activity: String = "idle",
        ) = buildJsonObject {
            put("type", "snapshot")
            putJsonObject("data") {
                put("messages", JsonArray(messages))
                put("historyCursor", JsonNull)
                put("hasOlderMessages", false)
                put("isStreaming", false)
                put("isBusy", isBusy)
                put("thinkingLevel", "off")
                put("activity", activity)
                put("activityMessage", "")
            }
        }
        fun textMessage(role: String, text: String, id: String? = null) = buildJsonObject {
            put("role", role)
            if (id != null) put("id", id)
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
        }
        val retention = HostRetentionId(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { retain() } returns Result.Success(retention)
            every { release(any()) } returns Unit
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                val id = HostSessionKey(workers.size.toLong() + 1L)
                val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
                workers[id] = events
                owners[id] = thirdArg()
                check(events.trySend(Result.Success(snapshot())).isSuccess)
                Result.Success(id)
            }
            every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
            every { send(any(), any()) } answers {
                val worker = firstArg<HostSessionKey>()
                val command = secondArg<HostCommand<*>>().toJsonObject()
                val type = command.getValue("type").jsonPrimitive.content
                val events = workers.getValue(worker)
                val reply = buildJsonObject {
                    put("id", command.getValue("id").jsonPrimitive.content)
                    put("type", "response")
                    put("command", type)
                    put("success", true)
                }
                when (type) {
                    "clear" -> {
                        check(events.trySend(Result.Success(snapshot())).isSuccess)
                        check(events.trySend(Result.Success(reply)).isSuccess)
                    }
                    "prompt" -> {
                        val prompt = command.getValue("message").jsonPrimitive.content
                        val id = command.getValue("id").jsonPrimitive.content
                        check(events.trySend(Result.Success(reply)).isSuccess)
                        check(events.trySend(Result.Success(snapshot(isBusy = true, activity = "working"))).isSuccess)
                        check(events.trySend(Result.Success(snapshot(listOf(
                            textMessage("user", prompt, "user-$id"),
                            textMessage("assistant", "Done: $prompt", "assistant-$id"),
                        )))).isSuccess)
                    }
                }
                Result.Success(Unit)
            }
            every { closeSession(any()) } answers { workers.getValue(firstArg()).close().let {} }
            coEvery { awaitClosed(any()) } coAnswers {
                owners.remove(firstArg<HostSessionKey>())
                Result.Success(Unit)
            }
        }
        val lock = ProjectLock(mockDispatchers())
        val store = ProjectStore(app, storage, mockDispatchers(dispatcher))
        val registry = ProjectSessionRegistry(host, device, store, mockDispatchers(dispatcher), lock, AppVisibility(mockDispatchers(dispatcher)))
        val chats = ProjectChats(store, lock, registry, mockk(), mockDispatchers(dispatcher))
        val providers = mockk<ProviderModelsClient> {
            every { state } returns MutableStateFlow<ProviderState>(Readiness.NotSetUp)
            coEvery { load() } returns Result.Success(Unit)
        }
        val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState())
            coEvery { start() } returns false
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            every { state } returns MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Loaded(alwaysOn = false))
            coEvery { ensureLoaded() } returns Result.Success(Unit)
        }
        val socketGateway = mockk<DeviceSocketGateway> {
            coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("socket-1"))
            coEvery { release(any()) } just Runs
        }
        val tracker = SessionNotificationTracker(chats, providers, device, AppVisibility(mockDispatchers()), mockDispatchers(dispatcher))
        val service = ServiceController.of(
            SessionService(chats, providers, credentials, device, setup, virtualScreenSettings, host, socketGateway, tracker, mockDispatchers(dispatcher, Dispatchers.Main.immediate), mockCrashReporter()),
            Intent(),
        )
        var destroyed = false
        try {
            service.create()
            runCurrent()
            val selectedCwd = chats.state.value.chat.data.cwd!!
            service.destroy()
            destroyed = true
            runCurrent()

            assertEquals("Done: Check calendar", chats.runScheduledTurn("/projects/calendar", "Check calendar").assertSuccess())
            assertEquals("Done: Check workspace", chats.runScheduledTurn(selectedCwd, "Check workspace").assertSuccess())

            chats.unload().assertSuccess()
            assertEquals(selectedCwd, chats.select(null).assertSuccess())
        } finally {
            if (!destroyed) service.destroy()
            chats.unload()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
