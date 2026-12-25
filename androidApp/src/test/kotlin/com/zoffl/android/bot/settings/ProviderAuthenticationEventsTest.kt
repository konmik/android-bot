package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderAuthenticationEventsTest {
    private class Harness(scheduler: TestCoroutineScheduler) {
        private val dispatcher = StandardTestDispatcher(scheduler)
        val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        private val worker = HostSessionKey(1L)
        private val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
            every { send(worker, any()) } answers {
                check(commands.trySend(secondArg<HostCommand<*>>().toJsonObject()).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(worker) } answers { events.close(); Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val client = ProviderTestClient(
            context = { Result.Success(ProviderContext()) },
            deviceControl = testDeviceControl(dispatcher),
            ioDispatcher = dispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(dispatcher)),
        )
        var loginId: String = ""

        fun active() = client.authentication.state.value as ProviderAuthState.Active

        fun emit(frame: JsonObject) {
            check(events.trySend(Result.Success(frame)).isSuccess)
        }

        fun notify(payload: String) = emit(buildJsonObject {
            put("type", "auth_event")
            put("requestId", loginId)
            put("event", appJson.parseToJsonElement(payload))
        })

        fun finish() = emit(buildJsonObject {
            put("type", "response")
            put("id", loginId)
            put("success", true)
            put("data", ProviderCatalog().toWireJson())
        })
    }

    @Test
    fun progressPrefersItsMessageAndFallsBackToInstructions() = runTest {
        val harness = Harness(testScheduler)
        val running = backgroundScope.async { harness.client.signIn("test", "api_key").assertSuccess() }
        try {
            harness.loginId = harness.commands.receive().getValue("id").jsonPrimitive.content
            harness.notify("""{"message":"Open your browser","instructions":"Ignored instructions"}""")
            runCurrent()
            assertEquals(UiText.Literal("Open your browser"), harness.active().message)
            harness.notify("""{"instructions":"Enter the displayed code"}""")
            runCurrent()
            assertEquals(UiText.Literal("Enter the displayed code"), harness.active().message)
            harness.notify("{}")
            runCurrent()
            assertNull(harness.active().message)
            harness.finish()
            running.await()
        } finally { harness.client.close(); runCurrent() }
    }

    @Test
    fun authenticationLinksFollowTheProtocolPriorityAndRetainTheLastUsableUrl() = runTest {
        val harness = Harness(testScheduler)
        val running = backgroundScope.async { harness.client.signIn("test", "api_key").assertSuccess() }
        try {
            harness.loginId = harness.commands.receive().getValue("id").jsonPrimitive.content
            harness.notify("""{"url":"https://direct.example","verificationUri":"https://verification.example","links":[{"url":"https://link.example"}]}""")
            runCurrent()
            assertEquals("https://direct.example", harness.active().url)
            harness.notify("""{"verificationUri":"https://verification.example","links":[{"url":"https://link.example"}]}""")
            runCurrent()
            assertEquals("https://verification.example", harness.active().url)
            harness.notify("""{"links":[{"url":"https://first.example"},{"url":"https://second.example"}]}""")
            runCurrent()
            assertEquals("https://first.example", harness.active().url)
            for (payload in listOf("{}", """{"links":[]}""", """{"links":[{}]}""")) {
                harness.notify(payload)
                runCurrent()
                assertEquals("https://first.example", harness.active().url)
            }
            harness.finish()
            running.await()
        } finally { harness.client.close(); runCurrent() }
    }

    @Test
    fun deviceCodesAndRecognizedEventTypesReplaceThePreviousValues() = runTest {
        val harness = Harness(testScheduler)
        val running = backgroundScope.async { harness.client.signIn("test", "api_key").assertSuccess() }
        try {
            harness.loginId = harness.commands.receive().getValue("id").jsonPrimitive.content
            harness.notify("""{"type":"device_code","userCode":"NEW-CODE"}""")
            runCurrent()
            assertEquals(ProviderAuthLinkMode.DeviceCode, harness.active().linkMode)
            assertEquals("NEW-CODE", harness.active().userCode)
            harness.notify("""{"type":"auth_url"}""")
            runCurrent()
            val browser = harness.active()
            assertEquals(ProviderAuthLinkMode.BrowserUrl, browser.linkMode)
            assertEquals("NEW-CODE", browser.userCode)
            harness.notify("""{"type":"future_progress"}""")
            runCurrent()
            assertEquals(browser, harness.active())
            harness.notify("{}")
            runCurrent()
            assertEquals(browser, harness.active())
            harness.finish()
            running.await()
        } finally { harness.client.close(); runCurrent() }
    }

    @Test
    fun closingAPromptOnlyClearsTheMatchingPrompt() = runTest {
        val harness = Harness(testScheduler)
        val running = backgroundScope.async { harness.client.signIn("test", "api_key").assertSuccess() }
        try {
            harness.loginId = harness.commands.receive().getValue("id").jsonPrimitive.content
            val prompt = AuthPrompt.Input(AuthInputKind.Secret, "API key")
            harness.emit(buildJsonObject {
                put("type", "auth_prompt")
                put("requestId", harness.loginId)
                put("prompt", prompt.toWireJson("current"))
            })
            runCurrent()
            assertEquals(prompt, harness.active().activePrompt?.prompt)
            harness.emit(buildJsonObject {
                put("type", "auth_prompt_closed")
                put("requestId", harness.loginId)
                put("promptId", "previous")
            })
            runCurrent()
            assertEquals(prompt, harness.active().activePrompt?.prompt)
            harness.emit(buildJsonObject {
                put("type", "auth_prompt_closed")
                put("requestId", harness.loginId)
                put("promptId", "current")
            })
            runCurrent()
            assertNull(harness.active().activePrompt)
            harness.finish()
            running.await()
        } finally { harness.client.close(); runCurrent() }
    }

    @Test
    fun unknownEventsAndNotificationsAfterCompletionLeaveAuthenticationUnchanged() = runTest {
        val harness = Harness(testScheduler)
        val running = backgroundScope.async { harness.client.signIn("test", "api_key").assertSuccess() }
        try {
            harness.loginId = harness.commands.receive().getValue("id").jsonPrimitive.content
            harness.finish()
            running.await()
            assertEquals(ProviderAuthState.Idle, harness.client.authentication.state.value)
            harness.notify("""{"message":"Late progress","url":"https://late.example","userCode":"LATE"}""")
            harness.emit(buildJsonObject { put("type", "future_event") })
            harness.emit(buildJsonObject {})
            runCurrent()
            assertEquals(ProviderAuthState.Idle, harness.client.authentication.state.value)
        } finally { harness.client.close(); runCurrent() }
    }
}
