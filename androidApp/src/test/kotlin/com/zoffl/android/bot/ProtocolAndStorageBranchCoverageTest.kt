package com.zoffl.android.bot

import android.app.Application
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatToolCallDetails
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.PhoneTapLocation
import com.zoffl.android.bot.gateway.runtime.PhoneToolAction
import com.zoffl.android.bot.gateway.runtime.decodeSessionHostEvent
import com.zoffl.android.bot.gateway.runtime.decodeSessionWireEvent
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.parseScreenshotSize
import com.zoffl.android.bot.gateway.runtime.parseToolCallDetails
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.AuthOption
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostEvent
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProtocolAndStorageBranchCoverageTest {
    @Test
    fun decodeSessionHostEventRejectsMalformedEnvelopeAndDecodesFatalAndIgnoredEvents() {
        assertTrue(decodeSessionHostEvent("{").assertFailure().isNotBlank())
        assertEquals(
            DecodedWireEvent.Fatal("Host stopped"),
            decodeSessionHostEvent(hostEventEnvelope("""{"type":"fatal","error":"Host stopped"}""")).assertSuccess(),
        )
        assertEquals(
            DecodedWireEvent.Fatal("The agent session stopped."),
            decodeSessionWireEvent("""{"type":"fatal"}""").assertSuccess(),
        )
        assertEquals(
            DecodedWireEvent.Ignored,
            decodeSessionWireEvent("""{"type":"future_event"}""").assertSuccess(),
        )
    }

    @Test
    fun parseToolCallDetailsHandlesBlankMalformedUnknownAndTapCoordinateEdgeCases() {
        assertNull(parseToolCallDetails("read", null))
        assertNull(parseToolCallDetails("read", "   "))
        assertNull(parseToolCallDetails("unknown_tool", """{"path":"/a"}"""))
        assertNull(parseToolCallDetails("read", "{invalid"))
        assertNull(parseToolCallDetails("phone", """{"screenshot":true}"""))
        assertEquals(ChatToolCallDetails.Command("*.kt"), parseToolCallDetails("find", """{"pattern":"*.kt"}"""))
        assertEquals(ChatToolCallDetails.Command("file.kt"), parseToolCallDetails("edit", """{"path":"/dir/file.kt"}"""))
        assertEquals(ChatToolCallDetails.Command("control.mjs"), parseToolCallDetails("bash", """{"command":"control.mjs"}"""))
        assertEquals(ChatToolCallDetails.Command("node other.mjs apps"), parseToolCallDetails("bash", """{"command":"node other.mjs apps"}"""))
        assertEquals(ChatToolCallDetails.Command("control.mjs batch"), parseToolCallDetails("bash", """{"command":"control.mjs batch"}"""))
        assertEquals(ChatToolCallDetails.Command("control.mjs batch 'invalid'"), parseToolCallDetails("bash", """{"command":"control.mjs batch 'invalid'"}"""))
        assertEquals(ChatToolCallDetails.Command("control.mjs batch 'unterminated"), parseToolCallDetails("bash", """{"command":"control.mjs batch 'unterminated"}"""))
        assertEquals(ChatToolCallDetails.Command("control.mjs batch \"unterminated"), parseToolCallDetails("bash", """{"command":"control.mjs batch \"unterminated"}"""))
        assertEquals(ChatToolCallDetails.Command("control.mjs tap \\"), parseToolCallDetails("bash", """{"command":"control.mjs tap \\"}"""))

        val batchCommand = "control.mjs batch --no-wait " +
            "\"[null,{\\\"command\\\":\\\"press\\\"},{\\\"command\\\":\\\"tap\\\",\\\"x\\\":10},{\\\"command\\\":\\\"tap\\\",\\\"y\\\":20},{\\\"command\\\":\\\"tap\\\",\\\"x\\\":12.5,\\\"y\\\":34.25},{\\\"command\\\":\\\"tap\\\",\\\"x\\\":1e20,\\\"y\\\":-1e20},{\\\"command\\\":\\\"type\\\",\\\"value\\\":\\\"a\\nb\\\"}]\""
        val phone = parseToolCallDetails(
            "bash",
            appJson.encodeToString(mapOf("command" to batchCommand)),
        ) as ChatToolCallDetails.Phone
        assertTrue(phone.includesScreenshot)
        assertEquals(
            listOf(
                PhoneToolAction.Press(""),
                PhoneToolAction.Tap(null),
                PhoneToolAction.Tap(null),
                PhoneToolAction.Tap(PhoneTapLocation(12.5f, 34.25f, "12.5", "34.25")),
                PhoneToolAction.Tap(PhoneTapLocation(1e20.toFloat(), (-1e20).toFloat(), (1e20).toString(), (-1e20).toString())),
                PhoneToolAction.Type,
            ),
            phone.actions,
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Tap(PhoneTapLocation(5f, 6f, "5", "6"))), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs tap \\5 6"}"""),
        )
        assertEquals(
            ChatToolCallDetails.Phone(listOf(PhoneToolAction.Press("")), includesScreenshot = false),
            parseToolCallDetails("bash", """{"command":"control.mjs press"}"""),
        )
    }

    @Test
    fun parseScreenshotSizeHandlesBlankEmptyNonScreenshotMissingResultAndMissingWidth() {
        assertNull(parseScreenshotSize("   "))
        assertNull(parseScreenshotSize("""{"ok":false}"""))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"results":[]}}"""))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"results":[{"command":"tap"}]}}"""))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"results":[{"command":"screenshot"}]}}"""))
        assertNull(parseScreenshotSize("""{"ok":true,"result":{"results":[{"command":"screenshot","result":{"height":160}}]}}"""))
    }

    @Test
    fun jsonNormalizerHandlesArgumentsOnlyNestedBracketsAndMalformedInputs() {
        assertEquals(
            DecodedWireEvent.Ignored,
            decodeSessionWireEvent("""{"type":"custom","arguments":{"list":[1,2],"text":"a\"b"}}""").assertSuccess(),
        )
        val malformed = listOf(
            "{\"content\":\"unterminated",
            "{\"arguments\":{\"a\":1",
            "{\"arguments\":{\"a\":\"unterminated",
            "}\"content\"",
            " :\"content\" ",
            "[:\"content\"]",
            " ,\"content\" ",
            "\"content\"",
            "[\"content\",\"value\"]",
            "{{\"arguments\":{}}}",
        )
        for (input in malformed) {
            assertTrue(decodeSessionWireEvent(input).assertFailure().isNotBlank())
        }
    }

    @Test
    fun providerHostGatewayRejectsOperationsWhenDisconnectedAndConnectIsIdempotent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = Channel<Result<String, String>>(Channel.UNLIMITED)
        val key = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns events.receiveAsFlow()
            every { closeSession(key) } answers {
                Unit.also { events.close() }
            }
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        try {
            assertFalse(gateway.isConnected())
            assertEquals("Provider settings stopped.", gateway.getCatalog(ProviderContext()).assertFailure())
            assertEquals("Provider settings stopped.", gateway.answerAuthentication("secret").assertFailure())

            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            assertTrue(gateway.isConnected())
            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            coVerify(exactly = 1) { host.openSession(any(), any(), any(), any(), any()) }
            assertEquals("No active authentication prompt.", gateway.answerAuthentication("secret").assertFailure())
        } finally {
            events.close()
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayHandlesConcurrentConnectAndIgnoresStaleSessionEvents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate1 = CompletableDeferred<HostSessionKey>()
        val gate2 = CompletableDeferred<HostSessionKey>()
        val events1 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val events2 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val key1 = HostSessionKey(1L)
        val key2 = HostSessionKey(2L)
        var opens = 0
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                if (++opens == 1) Result.Success(gate1.await()) else Result.Success(gate2.await())
            }
            every { events(key1) } returns events1.receiveAsFlow()
            every { events(key2) } returns events2.receiveAsFlow()
            every { closeSession(key1) } answers {
                Unit.also { events1.close() }
            }
            every { closeSession(key2) } returns Unit
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        val received = mutableListOf<ProviderHostEvent>()
        val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(received::add) }
        try {
            val first = async { gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly) }
            val second = async { gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly) }
            runCurrent()

            gate1.complete(key1)
            runCurrent()
            first.await().assertSuccess()

            gate2.complete(key2)
            runCurrent()
            assertEquals("Provider settings already connected.", second.await().assertFailure())
            verify(exactly = 1) { host.closeSession(key2) }
            coVerify(exactly = 1) { host.awaitClosed(key2) }

            events2.trySend(
                Result.Success(
                    hostEventEnvelope("""{"type":"catalog","data":${appJson.encodeToString(ProviderCatalog())}}"""),
                ),
            )
            runCurrent()
            events2.close()
            runCurrent()

            assertTrue(received.isEmpty())
            assertTrue(gateway.isConnected())
        } finally {
            collector.cancel()
            events1.close()
            events2.close()
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayIgnoresImmediateFrameBeforeSessionAssignment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val key = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns flow {
                emit(Result.Success(hostEventEnvelope("{}")))
                awaitCancellation()
            }
            every { closeSession(key) } returns Unit
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        try {
            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            assertTrue(gateway.isConnected())
        } finally {
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayDecodesAuthPromptOptionsDraftLoginAndMalformedAuthFrames() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = Channel<Result<String, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val key = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns events.receiveAsFlow()
            every { send(key, any()) } answers {
                check(commands.trySend(secondArg<HostCommand<*>>().toJsonObject()).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(key) } answers {
                Unit.also { events.close() }
            }
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
        val received = mutableListOf<ProviderHostEvent>()
        val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(received::add) }
        try {
            gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
            runCurrent()

            val loginJob = async { gateway.login(ProviderContext(), "openai", "api_key", "draft-1") }
            val command = commands.receive()
            val loginId = command.getValue("id").jsonPrimitive.content
            assertEquals("draft-1", command.getValue("draftId").jsonPrimitive.content)

            val ignoredFrames = listOf(
                """{"type":"response","success":true}""",
                """{"type":"auth_prompt_closed","promptId":"p1"}""",
                """{"type":"auth_prompt"}""",
                """{"type":"auth_prompt","requestId":"$loginId"}""",
                """{"type":"auth_prompt","requestId":"$loginId","prompt":"bad"}""",
                """{"type":"auth_prompt","requestId":"$loginId","prompt":{"type":"select","message":"Choose"}}""",
                """{"type":"auth_prompt","requestId":"$loginId","prompt":{"id":"p1","type":"select"}}""",
                """{"type":"auth_event","event":{"message":"No request"}}""",
            )
            for (frame in ignoredFrames) {
                events.trySend(Result.Success(hostEventEnvelope(frame)))
            }
            runCurrent()
            assertTrue(received.isEmpty())
            assertTrue(gateway.isConnected())

            events.trySend(
                Result.Success(
                    hostEventEnvelope(
                        """{"type":"auth_prompt","requestId":"$loginId","prompt":{"id":"p1","type":"select","message":"Choose","placeholder":"Pick","options":[{"id":"opt1","label":"First"},{"id":"opt2"},{"label":"NoId"}]}}""",
                    ),
                ),
            )
            runCurrent()
            assertEquals(
                listOf(
                    ProviderHostEvent.Auth(
                        loginId,
                        ProviderAuthUpdate.Prompt(
                            "p1",
                            AuthPrompt.Select("Choose", listOf(AuthOption("opt1", "First"))),
                        ),
                    ),
                ),
                received,
            )

            events.trySend(
                Result.Success(
                    hostEventEnvelope("""{"type":"auth_prompt_closed","requestId":"other-request","promptId":"p1"}"""),
                ),
            )
            runCurrent()
            assertEquals(1, received.size)

            events.trySend(
                Result.Success(
                    hostEventEnvelope("""{"type":"response","id":"$loginId","success":true,"data":${appJson.encodeToString(ProviderCatalog())}}"""),
                ),
            )
            assertEquals(ProviderCatalog(), loginJob.await().assertSuccess())
        } finally {
            collector.cancel()
            events.close()
            gateway.close()
            runCurrent()
        }
    }

    @Test
    fun providerHostGatewayDisconnectsOnMissingCatalogDataPromptIdOrProgressEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val invalidFrames = listOf(
            """{"type":"catalog"}""",
            """{"type":"auth_prompt_closed","requestId":"req-1"}""",
            """{"type":"auth_event","requestId":"req-1"}""",
        )
        for (frame in invalidFrames) {
            val events = Channel<Result<String, String>>(Channel.UNLIMITED)
            val key = HostSessionKey(1L)
            val host = mockk<AgentHostGateway> {
                coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
                every { events(key) } returns events.receiveAsFlow()
                every { closeSession(key) } answers {
                    Unit.also { events.close() }
                }
                coEvery { awaitClosed(key) } returns Result.Success(Unit)
            }
            val gateway = ProviderHostGateway(host, mockDispatchers(dispatcher))
            val received = mutableListOf<ProviderHostEvent>()
            val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(received::add) }
            try {
                gateway.connect("/workspace", "owner", DisplayPolicy.VirtualOnly).assertSuccess()
                runCurrent()
                events.trySend(Result.Success(hostEventEnvelope(frame)))
                runCurrent()
                assertFalse(gateway.isConnected())
                assertTrue(ProviderHostEvent.Disconnected("Invalid provider settings event.") in received)
            } finally {
                collector.cancel()
                events.close()
                gateway.close()
                runCurrent()
            }
        }
    }
}
