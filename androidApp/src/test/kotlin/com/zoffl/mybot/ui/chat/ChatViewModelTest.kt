package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.cwd
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationPhase
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")

    private fun steeringComponents() = TestComponents(TestComponentState(
        chat = ChatState(phase = ChatPhase.Responding, agentBusy = true, cwd = "/projects/first"),
        searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))

    @Test
    fun botDetailsReflectConfirmedEmptyBotSessionAndInstructions() = runTest {
        val bot = Project("Bot", "first", "fixture")
        val chat = ChatState(phase = ChatPhase.Ready, cwd = bot.cwd)
        val components = TestComponents(TestComponentState(chat = chat, projects = ProjectsState(listOf(bot))))
        val session = MutableStateFlow(ProjectSessionState("old-session", bot.cwd, chat, hasConfirmedEmptyHistory = true, botInstructions = "# Bot instructions"))
        val model = createChatViewModel(SavedStateHandle(), bot.cwd, components, actions = mockChatActions({}, null, {}), chat = Result.Success(session))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            assertNull(model.state.value.history.botDetails)
            session.value = session.value.copy(id = "fixture")
            assertEquals(BotChatDetails(bot.cwd, "# Bot instructions"), model.state.value.history.botDetails)
            session.value = session.value.copy(
                chat = chat.copy(messages = listOf(ChatMessage(ChatRole.Assistant, "Reply"))),
                hasConfirmedEmptyHistory = false,
                botInstructions = null,
            )
            assertNull(model.state.value.history.botDetails)
        } finally { store.clear() }
    }

    @Test
    fun stopRemainsAvailableBeforeNativeAcceptance() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(agentBusy = false)) }
        val actions = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { actions.add(it); true }))
        assertTrue(model.state.value.canStop())
        model.stop().assertSuccess()
        assertEquals(listOf(ChatControl.Stop), actions)
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready)) }
        assertFalse(model.state.value.canStop())
        assertTrue(model.state.value.canClear())
    }

    @Test
    fun clearRequiresAnIdleUnscheduledConversationAndReportsFailure() = runTest {
        val service = steeringComponents()
        val state = MutableStateFlow(ProjectSessionState("first-runtime", "/projects/first",
            chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), scheduled = 1))
        val actions = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { actions.add(it); false }), chat = Result.Success(state))
        assertFalse(model.state.value.canClear())
        model.clearChat().assertFailure()
        assertTrue(actions.isEmpty())
        state.value = state.value.copy(scheduled = 0)
        assertTrue(model.state.value.canClear())
        assertEquals("Control failed.", model.clearChat().assertFailure())
        assertEquals(listOf(ChatControl.Clear), actions)
        state.value = state.value.copy(chat = state.value.chat.copy(pendingControl = ChatControl.Clear))
        assertFalse(model.state.value.canSend())
        assertFalse(model.state.value.canClear())
        assertFalse(model.state.value.canSteer())
    }

    @Test
    fun steeringRequiresTheSelectedBusyConversation() = runTest {
        val service = steeringComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}))
        assertTrue(model.state.value.canSteer())
        assertFalse(model.state.value.canSend())
        model.steer(ChatPrompt("  ", emptyList())).assertFailure()
        for (phase in listOf(ChatPhase.Starting, ChatPhase.Ready, ChatPhase.Failed)) {
            service.update { it.copy(chat = it.chat.copy(phase = phase)) }
            assertFalse(model.state.value.canSteer())
            model.steer(ChatPrompt("Use a smaller change", emptyList())).assertFailure()
        }
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding, agentBusy = false)) }
        assertFalse(model.state.value.canSteer())
        service.update { it.copy(chat = it.chat.copy(agentBusy = true)) }
        service.update { it.copy(chat = it.chat.copy(cwd = "/projects/second")) }
        assertFalse(model.state.value.canSteer())
    }

    @Test
    fun aSuspendedConversationDisablesSteeringAndRejectsIt() = runTest {
        val service = steeringComponents()
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            chat = Result.Success(session),
            actions = mockChatActions({}, null, {}, steer = { prompts.add(it); true }))
        assertTrue(model.state.value.canSteer())
        session.value = session.value.copy(availability = SessionAvailability.Suspended)
        assertFalse(model.state.value.canSteer())
        model.steer(ChatPrompt("Keep the draft", emptyList())).assertFailure()
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun dependencyDataIsPresentBeforeTheFirstCollectorRunsAndCommandsSendPrompts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val project = Project("Project name", "first", "first-runtime")
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            projects = ProjectsState(listOf(project), project.folder), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<String>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, mockChatActions(sent::add, null, {}))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            assertEquals("Project name", model.state.value.topBar.title)
            assertEquals(ChatPhase.Ready, model.state.value.history.phase)
            assertTrue(model.state.value.context.isOpeningProject)
            runCurrent()
            model.send(ChatPrompt("Send once", emptyList())).assertSuccess()
            assertEquals(listOf("Send once"), sent)
        } finally { store.clear() }
    }

    @Test
    fun submissionRequiresTheSelectedConversation() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertTrue(model.state.value.canSend())
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/other")) }
        assertFalse(model.state.value.canSend())
    }

    @Test
    fun aRetainedComposerContinuesObservingItsOwnBackgroundContext() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
        service.updateChat("/projects/first") { it.copy(phase = ChatPhase.Responding, error = "Background progress") }
        assertEquals(ChatPhase.Responding, model.state.value.history.phase)
        assertEquals("Background progress", model.state.value.chatError)
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertFalse(model.state.value.canSend())
    }

    @Test
    fun missingContextPublishesItsFailureAndRejectsCommands() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        var sends = 0
        var history = 0
        var availabilityChecks = 0
        val dictation = Dictation(mockk<SpeechGateway> {
            every { events } returns emptyFlow()
            every { isAvailable() } answers { availabilityChecks++; Result.Success(true) }
            every { hasMicrophonePermission() } returns true
            every { cancel() } returns Result.Success(Unit)
        })
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ sends++ }, null, { history++ }), dictation = dictation,
            chat = Result.Failure("The chat context is unavailable."))
        model.setDictationResumed(true)
        model.toggleDictation()
        model.loadOlder().assertFailure()
        model.send(ChatPrompt("Keep draft", emptyList())).assertFailure()
        assertEquals("The chat context is unavailable.", model.state.value.context.error)
        assertEquals(0, sends)
        assertEquals(0, history)
        assertEquals(0, availabilityChecks)
    }

    @Test
    fun loadingHistoryRequiresTheSelectedConversation() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first")))
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, { loads++ }))
        model.loadOlder().assertSuccess()
        assertEquals(1, loads)
        service.update { it.copy(chat = it.chat.copy(cwd = "/projects/other")) }
        model.loadOlder().assertFailure()
        assertEquals(1, loads)
    }

    @Test
    fun imageSubmissionPreservesItsPayload() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ error("Expected image submission") }, { text, images -> sent.add(ChatPrompt(text, images)); true }, {}))

        assertTrue(model.state.value.canAttach())
        model.send(ChatPrompt("Explain this photo", listOf(image))).assertSuccess()
        assertEquals(listOf(ChatPrompt("Explain this photo", listOf(image))), sent)
    }

    @Test
    fun unavailableAndEmptyConversationsDoNotSend() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val sent = mutableListOf<String>()
        val dictation = Dictation(mockk<SpeechGateway> {
            every { events } returns emptyFlow()
            every { isAvailable() } returns Result.Success(true)
            every { hasMicrophonePermission() } returns true
            every { start(any()) } returns Result.Success(Unit)
            every { cancel() } returns Result.Success(Unit)
        })
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions(sent::add, null, {}),
            chat = Result.Success(session), dictation = dictation)
        model.send(ChatPrompt("", emptyList())).assertFailure()
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Responding))
        model.send(ChatPrompt("Draft", emptyList())).assertFailure()
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Starting))
        assertTrue(model.state.value.canSend())
        session.value = session.value.copy(pending = true)
        model.send(ChatPrompt("Draft", emptyList())).assertFailure()
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Ready), pending = false)
        model.setDictationResumed(true)
        model.toggleDictation()
        assertEquals(DictationPhase.Listening, dictation.state.value.phase)
        model.send(ChatPrompt("Draft", emptyList())).assertFailure()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun rejectedPromptIsExposedOnlyForItsOwnSession() {
        val rejected = ChatPrompt("Rejected draft", listOf(image))
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first")))
        val first = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(cwd = "/projects/second", rejectedPrompt = rejected)) }
        assertNull(first.state.value.rejectedPrompt)
        val second = createChatViewModel(SavedStateHandle(), "/projects/second", service, actions = mockChatActions({}, null, {}))
        assertEquals(rejected, second.state.value.rejectedPrompt)
    }

    @Test
    fun retainedComposerCannotSendOrLoadHistoryForAnotherSelectedSession() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        var sent = 0
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({ sent++ }, null, { loads++ }))
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
        model.send(ChatPrompt("Keep this draft", emptyList())).assertFailure()
        model.loadOlder().assertFailure()
        assertEquals(0, sent)
        assertEquals(0, loads)
        assertEquals("/projects/first", model.state.value.history.cwd)
    }
}
