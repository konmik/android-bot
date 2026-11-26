package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.every

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.zoffl.mybot.util.Result

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.stateful.chat.mockChatActions

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Before
import org.junit.After
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import kotlinx.coroutines.flow.MutableStateFlow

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
    fun instructionsFollowTheCurrentEmptyBotAndAreRemovedWhenMessagesArrive() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val bot = Project("Bot", "first", "fixture")
        val chat = ChatState(phase = ChatPhase.Ready, cwd = bot.cwd)
        val components = TestComponents(TestComponentState(chat = chat, projects = ProjectsState(listOf(bot))))
        val session = MutableStateFlow(ProjectSessionState("old-session", bot.cwd, chat, hasConfirmedEmptyHistory = true))
        val instructions = "# Bot instructions"
        val projects = mockk<ProjectStore> {
            coEvery { readInstructions(bot) } returnsMany listOf(Result.Success(instructions), Result.Success("  "))
        }
        val model = createChatViewModel(SavedStateHandle(), bot.cwd, components, actions = mockChatActions({}, null, {}),
            chat = Result.Success(session), projectStore = projects)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            assertNull(model.state.value.history.botDetails)
            coVerify(exactly = 0) { assertNotNull(projects.readInstructions(bot)) }
            session.value = session.value.copy(id = "fixture")
            runCurrent()
            assertEquals(instructions, model.state.value.history.botDetails?.instructions)

            session.value = session.value.copy(chat = chat.copy(modelName = "Changed model"))
            runCurrent()
            assertEquals(instructions, model.state.value.history.botDetails?.instructions)
            coVerify(exactly = 1) { assertNotNull(projects.readInstructions(bot)) }
            session.value = session.value.copy(
                chat = chat.copy(messages = listOf(ChatMessage(ChatRole.Assistant, "Reply"))),
                hasConfirmedEmptyHistory = false,
            )
            runCurrent()
            assertNull(model.state.value.history.botDetails)
            session.value = session.value.copy(chat = chat.copy(historyPageRevision = 1), hasConfirmedEmptyHistory = true)
            runCurrent()
            assertNotNull(model.state.value.history.botDetails)
            assertNull(model.state.value.history.botDetails?.instructions)
        } finally {
            store.clear()
            runCurrent()
        }
    }

    @Test
    fun replacesAnInstructionsReadWhenTheSameBotHasNewlyEmptyHistory() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val bot = Project("Bot", "first", "fixture")
        val chat = ChatState(phase = ChatPhase.Ready, cwd = bot.cwd)
        val components = TestComponents(TestComponentState(chat = chat, projects = ProjectsState(listOf(bot))))
        val session = MutableStateFlow(ProjectSessionState("fixture", bot.cwd, chat))
        val firstRead = CompletableDeferred<Result<String?, String>>()
        val secondRead = CompletableDeferred<Result<String?, String>>()
        var nextRead = firstRead
        val projects = mockk<ProjectStore> {
            coEvery { readInstructions(any()) } coAnswers {
                val read = nextRead
                nextRead = secondRead
                withContext(NonCancellable) { read.await() }
            }
        }
        val model = createChatViewModel(SavedStateHandle(), bot.cwd, components, actions = mockChatActions({}, null, {}),
            chat = Result.Success(session), projectStore = projects)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            coVerify(exactly = 0) { assertNotNull(projects.readInstructions(bot)) }
            session.value = session.value.copy(hasConfirmedEmptyHistory = true)
            runCurrent()

            session.value = session.value.copy(chat = chat.copy(historyPageRevision = 2))
            runCurrent()
            firstRead.complete(Result.Success("Old instructions"))
            runCurrent()

            assertNotNull(model.state.value.history.botDetails)
            assertNull(model.state.value.history.botDetails?.instructions)
            coVerify(exactly = 2) { assertNotNull(projects.readInstructions(bot)) }
            secondRead.complete(Result.Failure("Could not read instructions"))
            runCurrent()
            assertNotNull(model.state.value.history.botDetails)
            assertNull(model.state.value.history.botDetails?.instructions)
        } finally {
            firstRead.complete(Result.Success(null))
            secondRead.complete(Result.Success(null))
            store.clear()
            runCurrent()
        }
    }

    @Test
    fun stopRemainsAvailableBeforeNativeAcceptanceAndAfterSetupBecomesUnavailable() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(agentBusy = false), searchSettings = Readiness.NotSetUp) }
        val actions = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { actions.add(it); true }))
        model.editPrompt("Keep this draft")
        assertTrue(model.state.value.canStopChat())
        model.stop()
        runCurrent()
        assertEquals(listOf(ChatControl.Stop), actions)
        assertEquals("Keep this draft", model.state.value.composer.draft.text)
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready)) }
        assertFalse(model.state.value.canStopChat())
        assertTrue(model.state.value.canClearChat())
    }

    @Test
    fun clearRequiresAnIdleUnscheduledConversationAndRetainsFailedDrafts() = runTest {
        val service = steeringComponents()
        val state = MutableStateFlow(ProjectSessionState("first-runtime", "/projects/first",
            chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), scheduled = 1))
        val actions = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { actions.add(it); false }), chat = Result.Success(state))
        model.editPrompt("Keep the failed clear draft")
        assertFalse(model.state.value.canClearChat())
        model.clearChat()
        runCurrent()
        assertTrue(actions.isEmpty())
        state.value = state.value.copy(scheduled = 0)
        assertTrue(model.state.value.canClearChat())
        model.clearChat()
        runCurrent()
        assertEquals(listOf(ChatControl.Clear), actions)
        assertEquals("Control failed.", model.state.value.requests.error)
        assertEquals("Keep the failed clear draft", model.state.value.composer.draft.text)
        state.value = state.value.copy(chat = state.value.chat.copy(pendingControl = ChatControl.Clear))
        assertFalse(model.state.value.canSendDraft())
        assertFalse(model.state.value.canClearChat())
        assertFalse(model.state.value.canSteerDraft())
    }

    @Test
    fun clearCompletesAfterTheCallReturnsAndPreservesLaterEdits() = runTest {
        for (editDuringClear in listOf(false, true)) {
            val service = steeringComponents()
            service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
            val receipt = CompletableDeferred<Boolean>()
            val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
                actions = mockChatActions({}, null, {}, control = { receipt.await() }))
            val store = ViewModelStore().apply { put("chat", model) }
            try {
                model.editPrompt("Original draft")
                model.clearChat()
                assertFalse(model.state.value.canClearChat())
                assertEquals("Original draft", model.state.value.composer.draft.text)
                if (editDuringClear) model.editPrompt("Later draft")
                receipt.complete(true)
                runCurrent()
                assertEquals(if (editDuringClear) "Later draft" else "", model.state.value.composer.draft.text)
                assertTrue(model.state.value.canClearChat())
            } finally { store.clear() }
        }
    }

    @Test
    fun sendDoesNotSubmitTheDraftRemovedByClear() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
        val receipt = CompletableDeferred<Boolean>()
        val prompts = mutableListOf<String>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ prompts.add(it) }, null, {}, control = { receipt.await() }))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Draft to clear")
            model.clearChat()
            val submission = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }

            receipt.complete(true)
            assertFalse(submission.await())
            assertEquals(emptyList<String>(), prompts)
            assertEquals("", model.state.value.composer.draft.text)
        } finally { store.clear() }
    }

    @Test
    fun steeringRequiresAReadySetupAndTheSelectedBusyConversation() = runTest {
        val service = steeringComponents()
        val route = MutableStateFlow(ChatRouteState(cwd = "/projects/first", isOpeningProject = false))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}), route = route)
        assertFalse(model.state.value.canSteerDraft())
        model.editPrompt("  ")
        assertFalse(model.state.value.canSteerDraft())
        model.editPrompt("Use a smaller change")
        assertTrue(model.state.value.canSteerDraft())
        assertFalse(model.state.value.canSendDraft())
        for (phase in listOf(ChatPhase.Starting, ChatPhase.Ready, ChatPhase.Failed)) {
            service.update { it.copy(chat = it.chat.copy(phase = phase)) }
            assertFalse(model.state.value.canSteerDraft())
            assertFalse(model.steer())
        }
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding, agentBusy = false)) }
        assertFalse(model.state.value.canSteerDraft())
        service.update { it.copy(chat = it.chat.copy(agentBusy = true)) }
        route.value = route.value.copy(isOpeningProject = true)
        assertFalse(model.state.value.canSteerDraft())
        route.value = route.value.copy(isOpeningProject = false, setupRequired = true)
        assertFalse(model.state.value.canSteerDraft())
        route.value = route.value.copy(setupRequired = false)
        assertTrue(model.state.value.canSteerDraft())
        service.update { it.copy(searchSettings = Readiness.NotSetUp) }
        assertFalse(model.state.value.canSteerDraft())
        service.update { it.copy(searchSettings = readySearch(), chat = it.chat.copy(cwd = "/projects/second")) }
        assertFalse(model.state.value.canSteerDraft())
        assertEquals("Use a smaller change", model.state.value.composer.draft.text)
    }

    @Test
    fun aSuspendedConversationDisablesSteeringAndRejectsIt() = runTest {
        val service = steeringComponents()
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            chat = Result.Success(session),
            actions = mockChatActions({}, null, {}, steer = { prompts.add(it); true }))
        model.editPrompt("Keep the draft")
        assertTrue(model.state.value.canSteerDraft())

        session.value = session.value.copy(availability = SessionAvailability.Suspended)

        assertFalse(model.state.value.canSteerDraft())
        assertFalse(model.steer())
        assertTrue(prompts.isEmpty())
        assertEquals("Keep the draft", model.state.value.composer.draft.text)
    }

    @Test
    fun aSuspendedSteerOwnsOnlyItsSubmittedDraft() = runTest {
        val service = steeringComponents()
        val accepted = CompletableDeferred<Unit>()
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, steer = { prompt -> prompts.add(prompt); accepted.await(); true }))
        model.editPrompt("First instruction")
        val first = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.steer() }
        assertFalse(model.state.value.canSteerDraft())
        model.editPrompt("Later instruction")
        accepted.complete(Unit)
        assertTrue(first.await())
        assertEquals(listOf(ChatPrompt("First instruction", emptyList())), prompts)
        assertEquals("Later instruction", model.state.value.composer.draft.text)
        assertTrue(model.state.value.canSteerDraft())
    }

    @Test
    fun steeringClearsAcceptedDraftsAndRetainsRejectedDrafts() = runTest {
        val service = steeringComponents()
        var accepted = false
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, steer = { prompt -> prompts.add(prompt); accepted }))
        val text = "  Keep the original spacing  "
        model.editPrompt(text)
        assertFalse(model.steer())
        assertEquals(text, model.state.value.composer.draft.text)
        accepted = true
        assertTrue(model.steer())
        assertEquals("", model.state.value.composer.draft.text)
        assertEquals(listOf(text, text), prompts.map { it.text })
        service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt(text, emptyList()), error = "Steering rejected") }
        assertEquals(text, model.state.value.composer.draft.text)
        assertEquals(ChatPhase.Responding, model.state.value.history.phase)
    }

    @Test
    fun aRejectionBeforeTheSubmissionReturnsKeepsTheDraft() = runTest {
        for (steering in listOf(false, true)) {
            val service = steeringComponents()
            if (!steering) service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
            val receipt = CompletableDeferred<Unit>()
            val reject: suspend (ChatPrompt) -> Boolean = { prompt ->
                service.updateChat("/projects/first") { it.copy(rejectedPrompt = prompt) }
                receipt.await()
                true
            }
            val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
                actions = mockChatActions({}, { text, images -> reject(ChatPrompt(text, images)) }, {}, steer = reject))
            val store = ViewModelStore().apply { put("chat", model) }
            try {
                val text = "Retry this prompt"
                model.editPrompt(text)
                val submission = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                    if (steering) model.steer() else model.submit()
                }
                runCurrent()
                assertTrue(model.state.value.composer.promptRejected)

                receipt.complete(Unit)
                assertTrue(submission.await())
                runCurrent()
                assertEquals(text, model.state.value.composer.draft.text)
            } finally { store.clear() }
        }
    }

    @Test
    fun aRejectionDoesNotRestoreAnEarlierPromptAfterTheUserErasesANewerDraft() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
        val receipt = CompletableDeferred<Unit>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ receipt.await() }, null, {}))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            val text = "Earlier prompt"
            model.editPrompt(text)
            val submission = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
            model.editPrompt("New draft")
            model.editPrompt("")
            service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt(text, emptyList())) }
            runCurrent()

            receipt.complete(Unit)
            assertTrue(submission.await())
            runCurrent()
            assertEquals("", model.state.value.composer.draft.text)
        } finally { store.clear() }
    }

    @Test
    fun aSuspendedSubmissionOwnsItsDraftAndPreservesLaterEdits() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val accepted = CompletableDeferred<Unit>()
        val prompts = mutableListOf<String>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, { text, _ ->
            prompts.add(text)
            accepted.await()
            true
        }, {}))
        model.editPrompt("First draft")
        val first = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
        assertFalse(model.state.value.canSendDraft())
        model.editPrompt("Later draft")
        accepted.complete(Unit)
        assertTrue(first.await())
        assertEquals(listOf("First draft"), prompts)
        assertEquals("Later draft", model.state.value.composer.draft.text)
        assertTrue(model.state.value.canSendDraft())
    }

    @Test
    fun clearWaitsForSubmissionAndRechecksAvailabilityWhileStopCanRun() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
        val accepted = CompletableDeferred<Unit>()
        val controls = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ accepted.await() }, null, {}, control = { controls.add(it); true }))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Send first")
            val sending = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
            assertFalse(model.state.value.canSendDraft())
            assertTrue(model.state.value.canClearChat())

            model.clearChat()
            runCurrent()
            assertFalse(model.state.value.canClearChat())
            assertTrue(controls.isEmpty())

            service.updateChat("/projects/first") { it.copy(phase = ChatPhase.Responding, agentBusy = true) }
            assertTrue(model.state.value.canStopChat())
            model.stop()
            runCurrent()
            assertFalse(sending.isCompleted)
            assertEquals(listOf(ChatControl.Stop), controls)

            accepted.complete(Unit)
            assertTrue(sending.await())
            runCurrent()
            service.updateChat("/projects/first") { it.copy(phase = ChatPhase.Ready, agentBusy = false) }
            assertTrue(model.state.value.canClearChat())
            assertEquals(listOf(ChatControl.Stop), controls)
        } finally { store.clear() }
    }

    @Test
    fun cancellingASuspendedSubmissionReleasesItsOwnership() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val accepted = CompletableDeferred<Unit>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, { _, _ -> accepted.await(); true }, {}))
        model.editPrompt("Keep draft")
        val first = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
        assertFalse(model.state.value.canSendDraft())
        first.cancelAndJoin()
        assertTrue(model.state.value.canSendDraft())
        accepted.complete(Unit)
        assertTrue(model.submit())
        assertEquals("", model.state.value.composer.draft.text)
    }

    @Test
    fun cancellingAQueuedSendLetsTheNextSendProceed() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
        val receipt = CompletableDeferred<Boolean>()
        val prompts = mutableListOf<String>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ prompts.add(it) }, null, {}, control = { receipt.await() }))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Keep this draft")
            model.clearChat()
            val cancelled = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
            val next = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
            cancelled.cancelAndJoin()

            receipt.complete(false)
            runCurrent()
            assertTrue(next.isCompleted)
            assertTrue(next.await())
            assertEquals(listOf("Keep this draft"), prompts)
        } finally { store.clear() }
    }

    @Test
    fun dependencyDataIsPresentBeforeTheFirstCollectorRunsAndCommandsUseTheCurrentDraft() = runTest {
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
            model.editPrompt("Send once")
            assertTrue(model.submit())
            assertFalse(model.submit())
            assertEquals(listOf("Send once"), sent)
            runCurrent()
            assertEquals("", model.state.value.composer.draft.text)
        } finally { store.clear() }
    }

    @Test
    fun submissionAvailabilityChangesWhenOnlySetupChanges() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        model.editPrompt("Ready to send")
        assertFalse(model.state.value.canSendDraft())
        service.update { it.copy(searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))) }
        assertTrue(model.state.value.canSendDraft())
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/other")) }
        assertFalse(model.state.value.canSendDraft())
        assertEquals("Ready to send", model.state.value.composer.draft.text)
    }

    @Test
    fun aRetainedComposerContinuesObservingItsOwnBackgroundContext() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        model.editPrompt("Keep this draft")
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
        service.updateChat("/projects/first") { it.copy(phase = ChatPhase.Responding, error = "Background progress") }
        assertEquals(ChatPhase.Responding, model.state.value.history.phase)
        assertEquals("Background progress", model.state.value.composer.error)
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertEquals("Keep this draft", model.state.value.composer.draft.text)
        assertFalse(model.state.value.canSendDraft())
    }

    @Test
    fun missingContextPublishesItsFailureAndRejectsCommands() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        var sends = 0
        var history = 0
        var availabilityChecks = 0
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { availabilityChecks++; true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { error("No recognition should start") } })
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({ sends++ }, null, { history++ }), dictation = dictation,
            chat = Result.Failure("The chat context is unavailable."))
        model.editPrompt("Keep draft")
        model.setDictationResumed(true)
        model.toggleDictation()
        model.loadOlder()
        assertFalse(model.submit())
        assertEquals("The chat context is unavailable.", model.state.value.context.error)
        assertEquals(0, sends)
        assertEquals(0, history)
        assertEquals(0, availabilityChecks)
    }

    @Test
    fun aDraftRestoresFromItsOwnSavedState() {
        val service = TestComponents()
        val saved = SavedStateHandle()
        val store = ViewModelStore()
        val first = createChatViewModel(saved, "/projects/first", service, actions = mockChatActions({}, null, {}))
        store.put("chat", first)
        first.editPrompt("Retained draft")
        store.clear()
        val reopened = createChatViewModel(saved, "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertEquals("Retained draft", reopened.state.value.composer.draft.text)
        assertFalse(reopened.state.value.composer.attachmentMenu.isImporting)
    }

    @Test
    fun loadingHistoryRequiresTheCurrentSetupToBeReady() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first")))
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, { loads++ }))
        model.loadOlder()
        assertEquals(0, loads)
        service.update { it.copy(searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))) }
        model.loadOlder()
        assertEquals(1, loads)
    }

    @Test
    fun sharedChatChangesReachTheScreenWithoutReplacingItsDraft() {
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        model.editPrompt("Keep this draft")
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding, error = "Working")) }

        assertEquals(ChatPhase.Responding, model.state.value.history.phase)
        assertEquals("Working", model.state.value.composer.error)
        assertEquals("Keep this draft", model.state.value.composer.draft.text)
    }

    @Test
    fun aRetainedComposerDoesNotReceiveAnotherSessionsRejectedPrompt() {
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first")))
        val first = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(cwd = "/projects/second", rejectedPrompt = ChatPrompt("Other draft", emptyList()))) }

        assertEquals("", first.state.value.composer.draft.text)
        val second = createChatViewModel(SavedStateHandle(), "/projects/second", service, actions = mockChatActions({}, null, {}))
        assertEquals("Other draft", second.state.value.composer.draft.text)
    }

    @Test
    fun unrelatedAppChangesDoNotRestoreARejectedDraftTheUserCleared() {
        val rejected = ChatPrompt("Rejected draft", emptyList())
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first", rejectedPrompt = rejected)))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertEquals("Rejected draft", model.state.value.composer.draft.text)
        model.editPrompt("")
        service.update { it.copy(projects = it.projects.copy(error = "Unrelated project error")) }
        assertEquals("", model.state.value.composer.draft.text)
        service.update { it.copy(chat = it.chat.copy(rejectedPrompt = null)) }
        service.update { it.copy(chat = it.chat.copy(rejectedPrompt = rejected)) }
        assertEquals("Rejected draft", model.state.value.composer.draft.text)
    }

    @Test
    fun aRetainedProjectComposerRejectsTheActiveProjectsFailedPrompt() {
        val firstProject = Project("First", "first", "first-runtime")
        val secondProject = Project("Second", "second", "second-runtime")
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first"),
            projects = ProjectsState(listOf(firstProject, secondProject), firstProject.folder)))
        val first = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(cwd = "/projects/second", rejectedPrompt = ChatPrompt("Other project", emptyList())),
            projects = it.projects.copy(selectedFolder = secondProject.folder)) }
        assertEquals("", first.state.value.composer.draft.text)
        val second = createChatViewModel(SavedStateHandle(), "/projects/second", service, actions = mockChatActions({}, null, {}))
        assertEquals("Other project", second.state.value.composer.draft.text)
    }

    @Test
    fun acceptedImageSubmissionPreservesItsPayloadAndClearsTheComposer() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "/projects/first", service,
            actions = mockChatActions({ error("Expected image submission") }, { text, images -> sent.add(ChatPrompt(text, images)); true }, {}))
        model.editPrompt("Explain this photo")

        assertTrue(model.state.value.canAttachImage())
        assertTrue(model.submit())
        assertEquals(listOf(ChatPrompt("Explain this photo", listOf(image))), sent)
        assertEquals("", model.state.value.composer.draft.text)
        assertTrue(model.state.value.composer.draft.attachments.isEmpty())
    }

    @Test
    fun rejectedSubmissionKeepsTextAndAttachmentsForRetry() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val model = createChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "/projects/first", service, actions = mockChatActions({}, { _, _ -> false }, {}))
        model.editPrompt("Keep this draft")

        assertFalse(model.submit())
        assertEquals("Keep this draft", model.state.value.composer.draft.text)
        assertEquals(listOf(image), model.state.value.composer.draft.attachments)
    }

    @Test
    fun unavailableAndEmptyConversationsDoNotSend() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val sent = mutableListOf<String>()
        val recognizer = mockk<AndroidDictationRecognizer> {
            every { start(any()) } returns Result.Success(Unit)
            every { cancel() } returns Result.Success(Unit)
            every { destroy() } returns Result.Success(Unit)
        }
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer } })
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions(sent::add, null, {}),
            chat = Result.Success(session), dictation = dictation, hasMicrophonePermission = { true })
        assertFalse(model.submit())
        model.editPrompt("Draft")
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Responding))
        assertFalse(model.submit())
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Starting))
        assertTrue(model.state.value.canSendDraft())
        session.value = session.value.copy(pending = true)
        assertFalse(model.submit())
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Ready), pending = false)
        model.setDictationResumed(true)
        model.toggleDictation()
        assertEquals(DictationPhase.Listening, dictation.state.value.phase)
        assertFalse(model.submit())

        assertTrue(sent.isEmpty())
        assertEquals("Draft", model.state.value.composer.draft.text)
    }

    @Test
    fun restoringADraftPreservesTextAndImageReferences() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val original = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        original.editPrompt("Restored draft")

        val restored = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))

        assertEquals("Restored draft", restored.state.value.composer.draft.text)
        assertEquals(listOf(image), restored.state.value.composer.draft.attachments)
        restored.removeAttachment(image)
        assertTrue(createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {})).state.value.composer.draft.attachments.isEmpty())
    }

    @Test
    fun rejectedPromptsRestoreOnlyAnEmptyComposer() {
        val service = TestComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt("Rejected text", listOf(image))) }
        assertEquals("Rejected text", model.state.value.composer.draft.text)
        assertEquals(listOf(image), model.state.value.composer.draft.attachments)

        model.editPrompt("New draft")
        service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt("Late rejection", emptyList())) }
        assertEquals("New draft", model.state.value.composer.draft.text)
    }

    @Test
    fun replacingTheCurrentSessionDiscardsItsRetiredDraft() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val model = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        model.editPrompt("Retired draft")
        model.onChatContentDisposed(discardDraft = true)

        val retired = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        assertEquals("", retired.state.value.composer.draft.text)
        assertTrue(retired.state.value.composer.draft.attachments.isEmpty())
    }

    @Test
    fun retainedComposerCannotSendOrLoadHistoryForAnotherSelectedSession() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        var sent = 0
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({ sent++ }, null, { loads++ }))
        model.editPrompt("Keep this draft")
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
        assertFalse(model.submit())
        model.loadOlder()
        assertEquals(0, sent)
        assertEquals(0, loads)
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertEquals("Keep this draft", model.state.value.composer.draft.text)
    }

    @Test
    fun commandsRejectSetupLossBeforeSharedReadinessIsPublished() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))), dispatcher)
        var sent = 0
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({ sent++ }, null, { loads++ }))
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Keep this draft")
            assertTrue(model.state.value.canSendDraft())
            service.device.value = Readiness.NotSetUp
            assertTrue(model.state.value.canSendDraft())
            assertFalse(model.submit())
            model.loadOlder()
            assertEquals(0, sent)
            assertEquals(0, loads)
        } finally { store.clear() }
    }

}
