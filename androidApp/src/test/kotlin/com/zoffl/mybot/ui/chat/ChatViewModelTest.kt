package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer
import io.mockk.mockk
import io.mockk.every

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.stateful.chat.mockChatActions

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun stopRemainsAvailableBeforeNativeAcceptanceAndAfterSetupBecomesUnavailable() = runTest {
        val service = steeringComponents()
        service.update { it.copy(chat = it.chat.copy(agentBusy = false), searchSettings = Readiness.NotSetUp) }
        val actions = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { actions.add(it); true }))
        model.editPrompt(TextFieldValue("Keep this draft"))
        assertTrue(model.state.value.assertSuccess().canStop)
        assertTrue(model.stop())
        assertEquals(listOf(ChatControl.Stop), actions)
        assertEquals("Keep this draft", model.state.value.assertSuccess().composer.prompt.text)
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready)) }
        assertFalse(model.state.value.assertSuccess().canStop)
        assertTrue(model.state.value.assertSuccess().canClear)
    }

    @Test
    fun clearRequiresAnIdleUnscheduledConversationAndRetainsFailedDrafts() = runTest {
        val service = steeringComponents()
        val state = MutableStateFlow(ProjectSessionState("first-runtime", "/projects/first",
            chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), scheduled = 1))
        val actions = mutableListOf<ChatControl>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { actions.add(it); false }), chat = Result.Success(state))
        model.editPrompt(TextFieldValue("Keep the failed clear draft"))
        assertFalse(model.state.value.assertSuccess().canClear)
        assertFalse(model.clearChat())
        state.value = state.value.copy(scheduled = 0)
        assertTrue(model.state.value.assertSuccess().canClear)
        assertFalse(model.clearChat())
        assertEquals(listOf(ChatControl.Clear), actions)
        assertEquals("Keep the failed clear draft", model.state.value.assertSuccess().composer.prompt.text)
        state.value = state.value.copy(chat = state.value.chat.copy(pendingControl = ChatControl.Clear))
        assertFalse(model.state.value.assertSuccess().canSubmit)
        assertFalse(model.state.value.assertSuccess().canClear)
        assertFalse(model.state.value.assertSuccess().canSteer)
    }

    @Test
    fun clearCompletionSurvivesCallerCancellationAndPreservesLaterEdits() = runTest {
        for (editDuringClear in listOf(false, true)) {
            val service = steeringComponents()
            service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready, agentBusy = false)) }
            val receipt = CompletableDeferred<Boolean>()
            val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
                actions = mockChatActions({}, null, {}, control = { receipt.await() }))
            val store = ViewModelStore().apply { put("chat", model) }
            try {
                model.editPrompt(TextFieldValue("Original draft"))
                val clearing = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.clearChat() }
                assertFalse(model.state.value.assertSuccess().canClear)
                if (editDuringClear) model.editPrompt(TextFieldValue("Later draft"))
                clearing.cancelAndJoin()
                receipt.complete(true)
                runCurrent()
                assertEquals(if (editDuringClear) "Later draft" else "", model.state.value.assertSuccess().composer.prompt.text)
                assertTrue(model.state.value.assertSuccess().canClear)
            } finally { store.clear() }
        }
    }

    @Test
    fun steeringRequiresAReadySetupAndTheSelectedBusyConversation() = runTest {
        val service = steeringComponents()
        val route = MutableStateFlow(ChatRouteState(cwd = "/projects/first", loading = false, routeId = "fixture"))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}), route = route)
        assertFalse(model.state.value.assertSuccess().canSteer)
        model.editPrompt(TextFieldValue("  "))
        assertFalse(model.state.value.assertSuccess().canSteer)
        model.editPrompt(TextFieldValue("Use a smaller change"))
        assertTrue(model.state.value.assertSuccess().canSteer)
        assertFalse(model.canSubmit())
        for (phase in listOf(ChatPhase.Starting, ChatPhase.Ready, ChatPhase.Failed)) {
            service.update { it.copy(chat = it.chat.copy(phase = phase)) }
            assertFalse(model.state.value.assertSuccess().canSteer)
            assertFalse(model.steer())
        }
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding, agentBusy = false)) }
        assertFalse(model.state.value.assertSuccess().canSteer)
        service.update { it.copy(chat = it.chat.copy(agentBusy = true)) }
        route.value = route.value.copy(loading = true)
        assertFalse(model.state.value.assertSuccess().canSteer)
        route.value = route.value.copy(loading = false, setupRequired = true)
        assertFalse(model.state.value.assertSuccess().canSteer)
        route.value = route.value.copy(setupRequired = false)
        assertTrue(model.state.value.assertSuccess().canSteer)
        service.update { it.copy(searchSettings = Readiness.NotSetUp) }
        assertFalse(model.state.value.assertSuccess().canSteer)
        service.update { it.copy(searchSettings = readySearch(), chat = it.chat.copy(cwd = "/projects/second")) }
        assertFalse(model.state.value.assertSuccess().canSteer)
        assertEquals("Use a smaller change", model.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun aSuspendedConversationDisablesSteeringAndRejectsIt() = runTest {
        val service = steeringComponents()
        val session = MutableStateFlow(service.chat("/projects/first").value)
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            chat = Result.Success(session),
            actions = mockChatActions({}, null, {}, steer = { prompts.add(it); true }))
        model.editPrompt(TextFieldValue("Keep the draft"))
        assertTrue(model.state.value.assertSuccess().canSteer)

        session.value = session.value.copy(availability = SessionAvailability.Suspended)

        assertFalse(model.state.value.assertSuccess().canSteer)
        assertFalse(model.steer())
        assertTrue(prompts.isEmpty())
        assertEquals("Keep the draft", model.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun aSuspendedSteerOwnsOnlyItsSubmittedDraft() = runTest {
        val service = steeringComponents()
        val accepted = CompletableDeferred<Unit>()
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, steer = { prompt -> prompts.add(prompt); accepted.await(); true }))
        model.editPrompt(TextFieldValue("First instruction"))
        val first = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.steer() }
        assertFalse(model.state.value.assertSuccess().canSteer)
        model.editPrompt(TextFieldValue("Later instruction"))
        accepted.complete(Unit)
        assertTrue(first.await())
        assertEquals(listOf(ChatPrompt("First instruction", emptyList())), prompts)
        assertEquals("Later instruction", model.state.value.assertSuccess().composer.prompt.text)
        assertTrue(model.state.value.assertSuccess().canSteer)
    }

    @Test
    fun steeringClearsAcceptedDraftsAndRetainsRejectedDrafts() = runTest {
        val service = steeringComponents()
        var accepted = false
        val prompts = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, steer = { prompt -> prompts.add(prompt); accepted }))
        val text = "  Keep the original spacing  "
        model.editPrompt(TextFieldValue(text))
        assertFalse(model.steer())
        assertEquals(text, model.state.value.assertSuccess().composer.prompt.text)
        accepted = true
        assertTrue(model.steer())
        assertEquals("", model.state.value.assertSuccess().composer.prompt.text)
        assertEquals(listOf(text, text), prompts.map { it.text })
        service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt(text, emptyList()), error = "Steering rejected") }
        assertEquals(text, model.state.value.assertSuccess().composer.prompt.text)
        assertEquals(ChatPhase.Responding, model.state.value.assertSuccess().chat.phase)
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
        model.editPrompt(TextFieldValue("First draft"))
        val first = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
        assertFalse(model.state.value.assertSuccess().canSubmit)
        model.editPrompt(TextFieldValue("Later draft"))
        accepted.complete(Unit)
        assertTrue(first.await())
        assertEquals(listOf("First draft"), prompts)
        assertEquals("Later draft", model.state.value.assertSuccess().composer.prompt.text)
        assertTrue(model.canSubmit())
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
            model.editPrompt(TextFieldValue("Send first"))
            val sending = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
            assertFalse(model.state.value.assertSuccess().canSubmit)
            assertTrue(model.state.value.assertSuccess().canClear)

            val clearing = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.clearChat() }
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertFalse(model.state.value.assertSuccess().canClear)
            assertTrue(controls.isEmpty())

            service.updateChat("/projects/first") { it.copy(phase = ChatPhase.Responding, agentBusy = true) }
            assertTrue(model.state.value.assertSuccess().canStop)
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.stop() }
            runCurrent()
            assertTrue(stopping.isCompleted)
            assertTrue(stopping.await())
            assertFalse(sending.isCompleted)
            assertEquals(listOf(ChatControl.Stop), controls)

            accepted.complete(Unit)
            assertTrue(sending.await())
            assertFalse(clearing.await())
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
        model.editPrompt(TextFieldValue("Keep draft"))
        val first = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.submit() }
        assertFalse(model.canSubmit())
        first.cancelAndJoin()
        assertTrue(model.canSubmit())
        accepted.complete(Unit)
        assertTrue(model.submit())
        assertEquals("", model.state.value.assertSuccess().composer.prompt.text)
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
            assertEquals("Project name", model.state.value.assertSuccess().projectName)
            assertEquals(ChatPhase.Ready, model.state.value.assertSuccess().chat.phase)
            model.editPrompt(TextFieldValue("Send once"))
            assertTrue(model.submit())
            assertFalse(model.submit())
            assertEquals(listOf("Send once"), sent)
            runCurrent()
            assertEquals("", model.state.value.assertSuccess().composer.prompt.text)
        } finally { store.clear() }
    }

    @Test
    fun submissionAvailabilityChangesWhenOnlySetupChanges() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        model.editPrompt(TextFieldValue("Ready to send"))
        assertFalse(model.state.value.assertSuccess().canSubmit)
        service.update { it.copy(searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))) }
        assertTrue(model.state.value.assertSuccess().canSubmit)
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/other")) }
        assertFalse(model.state.value.assertSuccess().canSubmit)
        assertEquals("Ready to send", model.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun aRetainedComposerContinuesObservingItsOwnBackgroundContext() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        model.editPrompt(TextFieldValue("Keep this draft"))
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
        service.updateChat("/projects/first") { it.copy(phase = ChatPhase.Responding, error = "Background progress") }
        assertEquals(ChatPhase.Responding, model.state.value.assertSuccess().chat.phase)
        assertEquals("Background progress", model.state.value.assertSuccess().chat.error)
        assertEquals("/projects/first", model.state.value.assertSuccess().chat.cwd)
        assertEquals("Keep this draft", model.state.value.assertSuccess().composer.prompt.text)
        assertFalse(model.state.value.assertSuccess().canSubmit)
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
        model.editPrompt(TextFieldValue("Keep draft"))
        model.setDictationResumed(true)
        model.toggleDictation()
        model.loadOlder()
        assertFalse(model.submit())
        assertEquals("The chat context is unavailable.", model.state.value.assertFailure())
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
        first.editPrompt(TextFieldValue("Retained draft", TextRange(3)))
        store.clear()
        val reopened = createChatViewModel(saved, "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertEquals(TextFieldValue("Retained draft", TextRange(3)), reopened.state.value.assertSuccess().composer.prompt)
        assertFalse(reopened.state.value.assertSuccess().composer.importingImage)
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
        model.editPrompt(TextFieldValue("Keep this draft"))
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding, error = "Working")) }

        assertEquals(ChatPhase.Responding, model.state.value.assertSuccess().chat.phase)
        assertEquals("Working", model.state.value.assertSuccess().chat.error)
        assertEquals("Keep this draft", model.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun aRetainedComposerDoesNotReceiveAnotherSessionsRejectedPrompt() {
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first")))
        val first = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(cwd = "/projects/second", rejectedPrompt = ChatPrompt("Other draft", emptyList()))) }

        assertEquals("", first.state.value.assertSuccess().composer.prompt.text)
        val second = createChatViewModel(SavedStateHandle(), "/projects/second", service, actions = mockChatActions({}, null, {}))
        assertEquals("Other draft", second.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun unrelatedAppChangesDoNotRestoreARejectedDraftTheUserCleared() {
        val rejected = ChatPrompt("Rejected draft", emptyList())
        val service = TestComponents(TestComponentState(chat = ChatState(cwd = "/projects/first", rejectedPrompt = rejected)))
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        assertEquals("Rejected draft", model.state.value.assertSuccess().composer.prompt.text)
        model.editPrompt(TextFieldValue())
        service.update { it.copy(projects = it.projects.copy(error = "Unrelated project error")) }
        assertEquals("", model.state.value.assertSuccess().composer.prompt.text)
        service.update { it.copy(chat = it.chat.copy(rejectedPrompt = null)) }
        service.update { it.copy(chat = it.chat.copy(rejectedPrompt = rejected)) }
        assertEquals("Rejected draft", model.state.value.assertSuccess().composer.prompt.text)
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
        assertEquals("", first.state.value.assertSuccess().composer.prompt.text)
        val second = createChatViewModel(SavedStateHandle(), "/projects/second", service, actions = mockChatActions({}, null, {}))
        assertEquals("Other project", second.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun acceptedImageSubmissionPreservesItsPayloadAndClearsTheComposer() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "/projects/first", service,
            actions = mockChatActions({ error("Expected image submission") }, { text, images -> sent.add(ChatPrompt(text, images)); true }, {}))
        model.editPrompt(TextFieldValue("Explain this photo", TextRange(7)))

        assertTrue(model.state.value.assertSuccess().canAttachImages)
        assertTrue(model.submit())
        assertEquals(listOf(ChatPrompt("Explain this photo", listOf(image))), sent)
        assertEquals("", model.state.value.assertSuccess().composer.prompt.text)
        assertTrue(model.state.value.assertSuccess().composer.attachments.isEmpty())
    }

    @Test
    fun rejectedSubmissionKeepsTextSelectionAndAttachmentsForRetry() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val model = createChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "/projects/first", service, actions = mockChatActions({}, { _, _ -> false }, {}))
        model.editPrompt(TextFieldValue("Keep this draft", TextRange(4, 9)))

        assertFalse(model.submit())
        assertEquals(TextFieldValue("Keep this draft", TextRange(4, 9)), model.state.value.assertSuccess().composer.prompt)
        assertEquals(listOf(image), model.state.value.assertSuccess().composer.attachments)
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
        model.editPrompt(TextFieldValue("Draft"))
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Responding))
        assertFalse(model.submit())
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Starting))
        assertTrue(model.state.value.assertSuccess().canSubmit)
        session.value = session.value.copy(pending = true)
        assertFalse(model.submit())
        session.value = session.value.copy(chat = session.value.chat.copy(phase = ChatPhase.Ready), pending = false)
        model.setDictationResumed(true)
        model.toggleDictation()
        assertEquals(DictationPhase.Listening, dictation.state.value.phase)
        assertFalse(model.submit())

        assertTrue(sent.isEmpty())
        assertEquals("Draft", model.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun restoringADraftPreservesSelectionAndImageReferences() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val original = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        original.editPrompt(TextFieldValue("Restored draft", TextRange(12, 3)))

        val restored = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))

        assertEquals(TextFieldValue("Restored draft", TextRange(12, 3)), restored.state.value.assertSuccess().composer.prompt)
        assertEquals(listOf(image), restored.state.value.assertSuccess().composer.attachments)
        restored.removeAttachment(image)
        assertTrue(createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {})).state.value.assertSuccess().composer.attachments.isEmpty())
    }

    @Test
    fun rejectedPromptsRestoreOnlyAnEmptyComposer() {
        val service = TestComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}))
        service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt("Rejected text", listOf(image))) }
        assertEquals("Rejected text", model.state.value.assertSuccess().composer.prompt.text)
        assertEquals(TextRange(13), model.state.value.assertSuccess().composer.prompt.selection)
        assertEquals(listOf(image), model.state.value.assertSuccess().composer.attachments)

        model.editPrompt(TextFieldValue("New draft"))
        service.updateChat("/projects/first") { it.copy(rejectedPrompt = ChatPrompt("Late rejection", emptyList())) }
        assertEquals("New draft", model.state.value.assertSuccess().composer.prompt.text)
    }

    @Test
    fun replacingTheCurrentSessionDiscardsItsRetiredDraftAndPendingPicker() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val model = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        model.editPrompt(TextFieldValue("Retired draft"))
        model.requestImagePicker("/projects/first")
        model.leave(discardSession = true)

        val retired = createChatViewModel(saved, "/projects/first", TestComponents(), actions = mockChatActions({}, null, {}))
        assertEquals("", retired.state.value.assertSuccess().composer.prompt.text)
        assertTrue(retired.state.value.assertSuccess().composer.attachments.isEmpty())
        assertNull(saved.get<String>("pickerCwd"))
    }

    @Test
    fun retainedComposerCannotSendOrLoadHistoryForAnotherSelectedSession() = runTest {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        var sent = 0
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({ sent++ }, null, { loads++ }))
        model.editPrompt(TextFieldValue("Keep this draft"))
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
        assertFalse(model.submit())
        model.loadOlder()
        assertEquals(0, sent)
        assertEquals(0, loads)
        assertEquals("/projects/first", model.state.value.assertSuccess().chat.cwd)
        assertEquals("Keep this draft", model.state.value.assertSuccess().composer.prompt.text)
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
            model.editPrompt(TextFieldValue("Keep this draft"))
            assertTrue(model.canSubmit())
            service.device.value = Readiness.NotSetUp
            assertFalse(model.canSubmit())
            assertFalse(model.submit())
            model.loadOlder()
            assertEquals(0, sent)
            assertEquals(0, loads)
        } finally { store.clear() }
    }

}
