package com.zoffl.android.bot.ui.chat

import android.view.Surface
import com.zoffl.android.bot.util.AppDispatchers
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureChat
import com.zoffl.android.bot.fixtures.mockProjects
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockVirtualScreenPreview
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.ui.TestComponentState
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createChatViewModel
import com.zoffl.android.bot.ui.readyProvider
import com.zoffl.android.bot.ui.readySearch
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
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
import com.zoffl.android.bot.stateful.chat.data

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")

    private fun ChatViewModel.conversation(): ChatUiState.Conversation = assertIs(state.value)

    private fun steeringComponents() = TestComponents(TestComponentState(
        chat = ChatState.Responding(ChatConversationData(agentBusy = true, cwd = "/projects/first")),
        searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))

    @Test
    fun chatContentStateReflectsLoadingEmptyAndMessages() = runTest {
        val bot = Project("Bot", "first")
        val cwd = projectCwd(bot)
        val chat = ChatState.Ready(ChatConversationData(cwd = cwd))
        val components = TestComponents(TestComponentState(chat = chat, projects = ProjectsState(listOf(bot))))
        val session = MutableStateFlow(ProjectSessionState(
            "fixture", cwd, chat, hasConfirmedEmptyHistory = true, botInstructions = null, botInstructionsLoaded = false,
        ))
        val model = createChatViewModel(SavedStateHandle(), cwd, components, actions = mockChatActions({}, null, {}), chat = Result.Success(session))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            assertEquals(ChatContentState.Loading, model.conversation().history.content)
            session.value = session.value.copy(botInstructions = "# Bot instructions", botInstructionsLoaded = true)
            assertEquals(ChatContentState.Empty.Bot(cwd, "# Bot instructions"), model.conversation().history.content)
            session.value = session.value.copy(
                chat = ChatState.Ready(chat.data.copy(messages = listOf(ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Reply")))))),
                hasConfirmedEmptyHistory = false,
                botInstructions = null,
            )
            assertIs<ChatContentState.Messages>(model.conversation().history.content)
        } finally { store.clear() }
    }

    @Test
    fun generalChatEmptyContentRequiresConfirmedEmptyHistory() = runTest {
        val chat = ChatState.Starting(ChatConversationData(cwd = "/workspace"))
        val components = TestComponents(TestComponentState(chat = chat))
        val session = MutableStateFlow(ProjectSessionState("fixture", "/workspace", chat, hasConfirmedEmptyHistory = false))
        val model = createChatViewModel(SavedStateHandle(), "/workspace", components, actions = mockChatActions({}, null, {}), chat = Result.Success(session))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            assertEquals(ChatContentState.Loading, model.conversation().history.content)
            session.value = session.value.copy(chat = ChatState.Ready(chat.data), hasConfirmedEmptyHistory = true)
            assertEquals(ChatContentState.Empty.General, model.conversation().history.content)
        } finally { store.clear() }
    }

    @Test
    fun alreadyOpenSessionStartsReadyWithoutOpeningPhase() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val bot = Project("Bot", "first")
        val cwd = projectCwd(bot)
        val chat = ChatState.Ready(ChatConversationData(cwd = cwd))
        val session = ProjectSessionState("fixture", cwd, chat, loaded = true, hasConfirmedEmptyHistory = true)
        val state = MutableStateFlow(ProjectChatsState(
            projects = ProjectsState(listOf(bot), selectedFolder = bot.folder),
            sessions = mapOf(cwd to session),
            chat = chat,
        ))
        val projects = mockProjects(state).apply {
            coEvery { select(bot.folder) } returns Result.Success(cwd)
        }
        val model = ChatViewModel(
            SavedStateHandle(mapOf("project-folder" to bot.folder)),
            projects,
            mockk<Dictation>(relaxed = true) { every { this@mockk.state } returns MutableStateFlow(DictationState.Idle()) },
            mockk(relaxed = true),
            mockVirtualScreenPreview(),
            mockk(relaxed = true),
            mockAppAnalytics(),
            mockCrashReporter(),
        )
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            assertTrue(model.conversation().composer.inputEnabled)
            assertTrue(model.conversation().composer.sendEnabled)
            assertEquals(ChatContentState.Empty.Bot(cwd, null), model.conversation().history.content)
        } finally { store.clear() }
    }

    @Test
    fun stopRemainsAvailableBeforeNativeAcceptance() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = ChatState.Responding(it.chat.data.copy(agentBusy = false))) }
        var stops = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, stop = { stops++; true }))
        assertTrue(model.conversation().topBar.stopEnabled)
        model.stop().assertSuccess()
        assertEquals(1, stops)
        service.update { it.copy(chat = ChatState.Ready(it.chat.data)) }
        assertFalse(model.conversation().topBar.stopEnabled)
        assertTrue(model.conversation().topBar.clearEnabled)
    }

    @Test
    fun clearRequiresAnIdleUnscheduledConversationAndReportsFailure() = runTest {
        val service = steeringComponents()
        val state = MutableStateFlow(ProjectSessionState("first-runtime", "/projects/first",
            chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")), scheduled = 1))
        var clears = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, clear = { clears++; false }), chat = Result.Success(state))
        assertFalse(model.conversation().topBar.clearEnabled)
        state.value = state.value.copy(scheduled = 0)
        assertTrue(model.conversation().topBar.clearEnabled)
        assertEquals("Clear failed.", model.clearChat().assertFailure())
        assertEquals(1, clears)
        state.value = state.value.copy(chat = ChatState.Clearing(state.value.chat.data))
        assertFalse(model.conversation().composer.sendEnabled)
        assertFalse(model.conversation().topBar.clearEnabled)
        assertFalse(model.conversation().composer.steerEnabled)
    }

    @Test
    fun steeringRequiresTheSelectedBusyConversation() = runTest {
        val service = steeringComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}))
        assertTrue(model.conversation().composer.steerEnabled)
        assertFalse(model.conversation().composer.sendEnabled)
        model.steer(ChatPrompt("  ", emptyList())).assertFailure()
        for (chat in listOf(
            ChatState.Starting(ChatConversationData(cwd = "/projects/first", agentBusy = true)),
            ChatState.Ready(ChatConversationData(cwd = "/projects/first", agentBusy = true)),
            ChatState.Failed(ChatConversationData(cwd = "/projects/first", agentBusy = true), "Error"),
        )) {
            service.update { it.copy(chat = chat) }
            assertFalse(model.conversation().composer.steerEnabled)
        }
        service.update { it.copy(chat = ChatState.Responding(ChatConversationData(cwd = "/projects/first", agentBusy = false))) }
        assertFalse(model.conversation().composer.steerEnabled)
        service.update { it.copy(chat = ChatState.Responding(ChatConversationData(cwd = "/projects/second", agentBusy = true))) }
        assertFalse(model.conversation().composer.steerEnabled)
    }

    @Test
    fun aSuspendedConversationDisablesSteeringAndRejectsIt() = runTest {
        val service = steeringComponents()
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            chat = Result.Success(session),
            actions = mockChatActions({}, null, {}))
        assertTrue(model.conversation().composer.steerEnabled)
        session.value = session.value.copy(availability = SessionAvailability.Suspended)
        assertFalse(model.conversation().composer.steerEnabled)
    }

    @Test
    fun dependencyDataIsPresentBeforeTheFirstCollectorRunsAndCommandsSendPrompts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val project = Project("Project name", "first")
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")),
            projects = ProjectsState(listOf(project), project.folder), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<String>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, mockChatActions(sent::add, null, {}))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            assertEquals(UiText.Literal("Project name"), model.conversation().topBar.title)
            assertFalse(model.conversation().history.isStarting)
            assertFalse(model.conversation().composer.inputEnabled)
            runCurrent()
            model.send(ChatPrompt("Send once", emptyList())).assertSuccess()
            assertEquals(listOf("Send once"), sent)
        } finally { store.clear() }
    }

    @Test
    fun submissionRequiresTheSelectedConversation() {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first"))))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertTrue(model.conversation().composer.sendEnabled)
        service.update { it.copy(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/other"))) }
        assertFalse(model.conversation().composer.sendEnabled)
    }

    @Test
    fun aRetainedComposerContinuesObservingItsOwnBackgroundContext() {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first"))))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/second"))) }
        service.updateChat("/projects/first") { ChatState.Responding(it.data.copy(error = UiText.Literal("Background progress"))) }
        assertTrue(model.conversation().topBar.showStop)
        assertEquals(UiText.Literal("Background progress"), model.conversation().composer.chatError)
        assertEquals("/projects/first", model.conversation().cwd)
        assertFalse(model.conversation().composer.sendEnabled)
    }

    @Test
    fun missingContextPublishesItsFailureAndRejectsCommands() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}),
            chat = Result.Failure("The chat context is unavailable."))
        assertEquals(ChatUiState.Failed(UiText.Literal("The chat context is unavailable.")), model.state.value)
    }

    @Test
    fun loadingHistoryRequiresTheSelectedConversation() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState.NotStarted(ChatConversationData(cwd = "/projects/first"))))
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, { loads++ }))
        model.loadOlder().assertSuccess()
        assertEquals(1, loads)
        service.update { it.copy(chat = ChatState.NotStarted(ChatConversationData(cwd = "/projects/other"))) }
        assertFalse(model.conversation().composer.sendEnabled)
        assertFalse(model.conversation().composer.dictationEnabled)
    }

    @Test
    fun imageSubmissionPreservesItsPayload() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ error("Expected image submission") }, { text, images -> sent.add(ChatPrompt(text, images)); true }, {}))

        assertTrue(model.conversation().composer.attachEnabled)
        model.send(ChatPrompt("Explain this photo", listOf(image))).assertSuccess()
        assertEquals(listOf(ChatPrompt("Explain this photo", listOf(image))), sent)
    }

    @Test
    fun unavailableAndEmptyConversationsDoNotSend() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val sent = mutableListOf<String>()
        val dictation = Dictation(mockk<SpeechGateway> {
            every { events } returns emptyFlow()
            coEvery { isAvailable() } returns Result.Success(true)
            coEvery { start() } returns Result.Success(Unit)
            coEvery { cancel() } returns Result.Success(Unit)
        }, service.permissions, AppDispatchers())
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions(sent::add, null, {}),
            chat = Result.Success(session), dictation = dictation)
        model.send(ChatPrompt("", emptyList())).assertFailure()
        session.value = session.value.copy(chat = ChatState.Responding(session.value.chat.data))
        assertFalse(model.conversation().composer.sendEnabled)
        session.value = session.value.copy(chat = ChatState.Starting(session.value.chat.data))
        assertTrue(model.conversation().composer.sendEnabled)
        session.value = session.value.copy(pending = true)
        assertFalse(model.conversation().composer.sendEnabled)
        session.value = session.value.copy(chat = ChatState.Ready(session.value.chat.data), pending = false)
        model.toggleDictation()
        assertIs<DictationState.Listening>(dictation.state.value)
        assertFalse(model.conversation().composer.sendEnabled)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun rejectedPromptIsExposedOnlyForItsOwnSession() = runTest {
        val rejected = ChatPrompt("Rejected draft", listOf(image))
        val rejectedStream = MutableSharedFlow<Pair<String, ChatPrompt>>(extraBufferCapacity = 4)
        val service = TestComponents(TestComponentState(chat = ChatState.NotStarted(ChatConversationData(cwd = "/projects/first"))))
        val projects = mockProjects(service.sessions).apply {
            every { rejectedPrompts } returns rejectedStream
            coEvery { select(any()) } coAnswers { Result.Success(firstArg<String?>()?.let { "/projects/$it" } ?: "/workspace") }
        }
        val dictation = Dictation(mockk<SpeechGateway> {
            every { events } returns emptyFlow()
            coEvery { isAvailable() } returns Result.Success(false)
            coEvery { cancel() } returns Result.Success(Unit)
        }, service.permissions, AppDispatchers())
        val first = fixtureChat(SavedStateHandle(), "/projects/first", service.sessions, mockChatActions({}, null, {}),
            Result.Success(service.chat("/projects/first")), dictation, { Result.Failure("unused") }, openingProjects = projects)
        val second = fixtureChat(SavedStateHandle(), "/projects/second", service.sessions, mockChatActions({}, null, {}),
            Result.Success(service.chat("/projects/second")), dictation, { Result.Failure("unused") }, openingProjects = projects)
        rejectedStream.tryEmit("/projects/second" to rejected)
        runCurrent()
        assertNull(first.conversation().rejectedPrompt)
        val received = second.conversation().rejectedPrompt
        assertEquals(rejected, received?.prompt)
        assertTrue(second.consumeRejectedPrompt(received!!.id))
        assertNull(second.conversation().rejectedPrompt)
    }

    @Test
    fun retainedComposerCannotSendOrLoadHistoryForAnotherSelectedSession() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/second"))) }
        assertFalse(model.conversation().composer.sendEnabled)
        assertFalse(model.conversation().composer.dictationEnabled)
        assertEquals("/projects/first", model.conversation().cwd)
    }

    @Test
    fun virtualScreenPreviewStateMirrorsComponentAndHidesOnClear() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first"))))
        val previewState = MutableStateFlow<VirtualScreenPreviewState>(VirtualScreenPreviewState.Hidden)
        val preview = mockk<VirtualScreenPreview> {
            every { state } returns previewState
            every { toggle() } answers {
                previewState.value = if (previewState.value is VirtualScreenPreviewState.Hidden) {
                    VirtualScreenPreviewState.Inactive
                } else {
                    VirtualScreenPreviewState.Hidden
                }
            }
            every { hide() } answers {
                previewState.value = VirtualScreenPreviewState.Hidden
            }
            every { attachSurface(any()) } returns Unit
            every { detachSurface(any()) } returns Unit
        }
        val model = createChatViewModel(
            SavedStateHandle(),
            "/projects/first",
            service,
            actions = mockChatActions({}, null, {}),
            virtualScreenPreview = preview,
        )
        val store = ViewModelStore().apply { put("chat", model) }

        assertEquals(VirtualScreenPreviewState.Hidden, model.conversation().topBar.virtualScreenPreview)

        val surface = mockk<Surface>()
        model.attachVirtualScreenSurface(surface)
        verify(exactly = 1) { preview.attachSurface(surface) }
        model.detachVirtualScreenSurface(surface)
        verify(exactly = 1) { preview.detachSurface(surface) }

        model.toggleVirtualScreenPreview()
        assertEquals(VirtualScreenPreviewState.Inactive, model.conversation().topBar.virtualScreenPreview)

        val active = VirtualScreenPreviewState.Active(720, 1616, 3L)
        previewState.value = active
        assertEquals(active, model.conversation().topBar.virtualScreenPreview)

        model.toggleVirtualScreenPreview()
        assertEquals(VirtualScreenPreviewState.Hidden, model.conversation().topBar.virtualScreenPreview)

        model.toggleVirtualScreenPreview()
        assertEquals(VirtualScreenPreviewState.Inactive, model.conversation().topBar.virtualScreenPreview)

        store.clear()
        verify(exactly = 1) { preview.hide() }
        assertEquals(VirtualScreenPreviewState.Hidden, previewState.value)
    }

    @Test
    fun composerStatusMessageRequiresActiveNonEmptyMessage() {
        val service = TestComponents(TestComponentState(chat = ChatState.Responding(ChatConversationData(
            cwd = "/projects/first",
            activity = PiActivity.Working,
            activityMessage = "Working...",
        ))))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertEquals("Working...", model.conversation().composer.statusMessage)
        service.updateChat("/projects/first") { ChatState.Responding(it.data.copy(activity = PiActivity.Working, activityMessage = "")) }
        assertNull(model.conversation().composer.statusMessage)
        service.updateChat("/projects/first") { ChatState.Responding(it.data.copy(activity = PiActivity.Working, activityMessage = null)) }
        assertNull(model.conversation().composer.statusMessage)
        service.updateChat("/projects/first") { ChatState.Ready(it.data.copy(activity = PiActivity.Idle, activityMessage = "Working...")) }
        assertNull(model.conversation().composer.statusMessage)
    }
}
