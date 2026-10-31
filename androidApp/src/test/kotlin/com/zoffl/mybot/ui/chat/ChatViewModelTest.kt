package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.search.SearchSetupState
import com.zoffl.mybot.search.SearchSettings
import com.zoffl.mybot.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.chat.ChatActions

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.zoffl.mybot.result.Result
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.search.SearchPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.Before
import org.junit.After
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @get:Rule
    val temporary = TemporaryFolder()

    private val image = ChatImage("/sessions/first/attachments/photo.png", "image/png")

    @Test
    fun aDraftRestoresFromItsOwnSavedStateWithoutRetainingAttachmentRequests() {
        val service = TestComponents()
        val saved = SavedStateHandle()
        val store = ViewModelStore()
        val first = createChatViewModel(saved, "first", service, actions = ChatActions({}, null, {}))
        store.put("chat", first)
        first.editPrompt(TextFieldValue("Retained draft", TextRange(3)))
        first.requestImagePicker("first")
        store.clear()
        val reopened = createChatViewModel(saved, "first", service, actions = ChatActions({}, null, {}))
        assertEquals(TextFieldValue("Retained draft", TextRange(3)), reopened.state.value.composer.prompt)
        assertNull(reopened.state.value.composer.attachmentRequest)
        assertFalse(reopened.state.value.composer.importingImage)
    }

    @Test
    fun consumingAPickerRequestKeepsItsResultTargetAcrossRecreation() {
        val saved = SavedStateHandle()
        val model = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.requestImagePicker("first")
        assertEquals(AttachmentRequest.Picker, model.state.value.composer.attachmentRequest)

        model.consumeAttachmentRequest(AttachmentRequest.Picker)

        assertNull(model.state.value.composer.attachmentRequest)
        val restored = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        assertNull(restored.state.value.composer.attachmentRequest)
        assertEquals("first", restored.takePickerSession())
        assertNull(restored.takePickerSession())
    }

    @Test
    fun failingToLaunchThePickerClearsItsTargetAndExposesTheFailure() {
        val model = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.requestImagePicker("first")
        model.consumeAttachmentRequest(AttachmentRequest.Picker)
        model.imagePickerLaunchFailed("Picker unavailable")

        assertNull(model.takePickerSession())
        assertEquals("Picker unavailable", model.state.value.composer.attachmentError)
    }

    @Test
    fun leavingTheComposerDiscardsAnUnlaunchedAttachmentRequest() {
        val model = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.requestImagePicker("first")

        model.leave(discardSession = true)

        assertNull(model.state.value.composer.attachmentRequest)
        assertNull(model.takePickerSession())
    }

    @Test
    fun loadingHistoryRequiresTheCurrentSetupToBeReady() {
        val service = TestComponents()
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), null, service, actions = ChatActions({}, null, { loads++ }))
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
        val service = TestComponents(TestComponentState(chat = ChatState(sessionId = "first")))
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = ChatActions({}, null, {}))
        model.editPrompt(TextFieldValue("Keep this draft"))
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding, error = "Working")) }

        assertEquals(ChatPhase.Responding, model.state.value.chat.phase)
        assertEquals("Working", model.state.value.chat.error)
        assertEquals("Keep this draft", model.state.value.composer.prompt.text)
    }

    @Test
    fun aRetainedComposerDoesNotReceiveAnotherSessionsRejectedPrompt() {
        val service = TestComponents(TestComponentState(chat = ChatState(sessionId = "first")))
        val first = createChatViewModel(SavedStateHandle(), "first", service, actions = ChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(sessionId = "second", rejectedPrompt = ChatPrompt("Other draft", emptyList()))) }

        assertEquals("", first.state.value.composer.prompt.text)
        val second = createChatViewModel(SavedStateHandle(), "second", service, actions = ChatActions({}, null, {}))
        assertEquals("Other draft", second.state.value.composer.prompt.text)
    }

    @Test
    fun unrelatedAppChangesDoNotRestoreARejectedDraftTheUserCleared() {
        val rejected = ChatPrompt("Rejected draft", emptyList())
        val service = TestComponents(TestComponentState(chat = ChatState(sessionId = "first", rejectedPrompt = rejected)))
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = ChatActions({}, null, {}))
        assertEquals("Rejected draft", model.state.value.composer.prompt.text)
        model.editPrompt(TextFieldValue())
        service.update { it.copy(projects = it.projects.copy(error = "Unrelated project error")) }
        assertEquals("", model.state.value.composer.prompt.text)
        service.update { it.copy(chat = it.chat.copy(rejectedPrompt = null)) }
        service.update { it.copy(chat = it.chat.copy(rejectedPrompt = rejected)) }
        assertEquals("Rejected draft", model.state.value.composer.prompt.text)
    }

    @Test
    fun aRetainedProjectComposerRejectsTheActiveProjectsFailedPrompt() {
        val firstProject = Project("first-project", "First", "first", "first")
        val secondProject = Project("second-project", "Second", "second", "second")
        val service = TestComponents(TestComponentState(chat = ChatState(sessionId = "first"),
            projects = ProjectsState(listOf(firstProject, secondProject), firstProject.id)))
        val first = createChatViewModel(SavedStateHandle(), "first", service, firstProject.id, actions = ChatActions({}, null, {}))
        service.update { it.copy(chat = ChatState(sessionId = "second", rejectedPrompt = ChatPrompt("Other project", emptyList())),
            projects = it.projects.copy(selectedId = secondProject.id)) }
        assertEquals("", first.state.value.composer.prompt.text)
        val second = createChatViewModel(SavedStateHandle(), "second", service, secondProject.id, actions = ChatActions({}, null, {}))
        assertEquals("Other project", second.state.value.composer.prompt.text)
    }

    @Test
    fun acceptedImageSubmissionPreservesItsPayloadAndClearsTheComposer() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<ChatPrompt>()
        val model = createChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "first", service,
            actions = ChatActions({ error("Expected image submission") }, { text, images -> sent.add(ChatPrompt(text, images)); true }, {}))
        model.editPrompt(TextFieldValue("Explain this photo", TextRange(7)))

        assertTrue(model.state.value.canAttachImages)
        assertTrue(model.submit())
        assertEquals(listOf(ChatPrompt("Explain this photo", listOf(image))), sent)
        assertEquals("", model.state.value.composer.prompt.text)
        assertTrue(model.state.value.composer.attachments.isEmpty())
    }

    @Test
    fun rejectedSubmissionKeepsTextSelectionAndAttachmentsForRetry() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val model = createChatViewModel(SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType))), "first", service, actions = ChatActions({}, { _, _ -> false }, {}))
        model.editPrompt(TextFieldValue("Keep this draft", TextRange(4, 9)))

        assertFalse(model.submit())
        assertEquals(TextFieldValue("Keep this draft", TextRange(4, 9)), model.state.value.composer.prompt)
        assertEquals(listOf(image), model.state.value.composer.attachments)
    }

    @Test
    fun unavailableAndEmptyConversationsDoNotSend() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "first"), searchSettings = readySearch(), provider = readyProvider(),
            device = Readiness.Ready(DeviceControlState()), credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        val sent = mutableListOf<String>()
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = ChatActions(sent::add, null, {}))
        assertFalse(model.submit())
        model.editPrompt(TextFieldValue("Draft"))
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding)) }
        assertFalse(model.submit())
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Starting)) }
        assertFalse(model.submit())
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Ready)) }
        model.setDictationBusy(true)
        assertFalse(model.submit())

        assertTrue(sent.isEmpty())
        assertEquals("Draft", model.state.value.composer.prompt.text)
    }

    @Test
    fun restoringADraftPreservesSelectionAndImageReferences() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val original = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        original.editPrompt(TextFieldValue("Restored draft", TextRange(12, 3)))

        val restored = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))

        assertEquals(TextFieldValue("Restored draft", TextRange(12, 3)), restored.state.value.composer.prompt)
        assertEquals(listOf(image), restored.state.value.composer.attachments)
        restored.removeAttachment(image)
        assertTrue(createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {})).state.value.composer.attachments.isEmpty())
    }

    @Test
    fun rejectedPromptsRestoreOnlyAnEmptyComposer() {
        val model = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.receiveRejectedPrompt(ChatPrompt("Rejected text", listOf(image)))
        assertEquals("Rejected text", model.state.value.composer.prompt.text)
        assertEquals(TextRange(13), model.state.value.composer.prompt.selection)
        assertEquals(listOf(image), model.state.value.composer.attachments)

        model.editPrompt(TextFieldValue("New draft"))
        model.receiveRejectedPrompt(ChatPrompt("Late rejection", emptyList()))
        assertEquals("New draft", model.state.value.composer.prompt.text)
    }

    @Test
    fun pendingCameraCaptureSurvivesRecreationAndIsConsumedOnce() {
        val saved = SavedStateHandle()
        createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {})).beginCamera("/cache/capture.jpg", "first")
        val restored = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))

        assertEquals(CameraCapture("/cache/capture.jpg", "first"), restored.takeCameraCapture())
        assertNull(restored.takeCameraCapture())
    }

    @Test
    fun replacingTheCurrentSessionDiscardsItsRetiredDraftAndPendingPicker() {
        val saved = SavedStateHandle(mapOf("attachments" to arrayListOf(image.path, image.mimeType)))
        val model = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.editPrompt(TextFieldValue("Retired draft"))
        model.beginPicker("first")
        model.leave(discardSession = true)

        val retired = createChatViewModel(saved, "first", TestComponents(), actions = ChatActions({}, null, {}))
        assertEquals("", retired.state.value.composer.prompt.text)
        assertTrue(retired.state.value.composer.attachments.isEmpty())
        assertNull(retired.takePickerSession())
    }

    @Test
    fun anInactiveOrDifferentConversationCannotReceiveAnImage() = runTest {
        val first = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        val second = createChatViewModel(SavedStateHandle(), "second", TestComponents(), actions = ChatActions({}, null, {}))
        second.enter()
        var loads = 0
        first.importImage(this, "first") { loads++; Result.Success(ChatImage("/attachments/first.jpg", "image/jpeg")) }
        second.importImage(this, "first") { loads++; Result.Success(ChatImage("/attachments/second.jpg", "image/jpeg")) }
        runCurrent()

        assertEquals(0, loads)
        assertTrue(first.state.value.composer.attachments.isEmpty())
        assertTrue(second.state.value.composer.attachments.isEmpty())
        assertNull(first.state.value.composer.attachmentError)
        assertNull(second.state.value.composer.attachmentError)
    }

    @Test
    fun recreatingDuringImportKeepsTheCameraImportAndItsResult() = runTest {
        val capture = temporary.newFile("recreated-capture.jpg")
        val imported = CompletableDeferred<ChatImage>()
        val model = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.enter()
        model.importImage(this, "first", capture) { Result.Success(imported.await()) }
        model.leave(recreating = true)
        runCurrent()

        assertTrue(capture.exists())
        assertTrue(model.state.value.composer.importingImage)
        model.enter()
        imported.complete(image)
        runCurrent()

        assertEquals(listOf(image), model.state.value.composer.attachments)
        assertFalse(model.state.value.composer.importingImage)
        assertFalse(capture.exists())
    }

    @Test
    fun leavingDuringImportRemovesTheCameraIntermediateAndReleasesTheComposer() = runTest {
        val capture = temporary.newFile("capture.jpg")
        val model = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.enter()
        model.importImage(this, "first", capture) { awaitCancellation() }
        model.leave()
        runCurrent()

        assertFalse(capture.exists())
        assertFalse(model.state.value.composer.importingImage)
        assertTrue(model.state.value.composer.attachments.isEmpty())
    }

    @Test
    fun anOldImportCannotChangeTheReopenedComposersBusyStateOrImages() = runTest {
        val old = CompletableDeferred<ChatImage>()
        val current = CompletableDeferred<ChatImage>()
        val model = createChatViewModel(SavedStateHandle(), "first", TestComponents(), actions = ChatActions({}, null, {}))
        model.enter()
        model.importImage(this, "first") { withContext(NonCancellable) { Result.Success(old.await()) } }
        runCurrent()
        model.leave()
        model.enter()
        model.importImage(this, "first") { Result.Success(current.await()) }
        runCurrent()
        old.complete(ChatImage("/sessions/first/attachments/stale.png", "image/png"))
        runCurrent()

        assertTrue(model.state.value.composer.importingImage)
        assertTrue(model.state.value.composer.attachments.isEmpty())

        current.complete(image)
        runCurrent()
        assertFalse(model.state.value.composer.importingImage)
        assertEquals(listOf(image), model.state.value.composer.attachments)
    }
    @Test
    fun retainedComposerCannotSendOrLoadHistoryForAnotherSelectedSession() {
        val service = TestComponents(TestComponentState(chat = ChatState(phase = ChatPhase.Ready, sessionId = "first"),
            searchSettings = readySearch(), provider = readyProvider(), device = Readiness.Ready(DeviceControlState()),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin))))
        var sent = 0
        var loads = 0
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = ChatActions({ sent++ }, null, { loads++ }))
        model.editPrompt(TextFieldValue("Keep this draft"))
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "second")) }
        assertFalse(model.submit())
        model.loadOlder()
        assertEquals(0, sent)
        assertEquals(0, loads)
        assertEquals("first", model.state.value.chat.sessionId)
        assertEquals("Keep this draft", model.state.value.composer.prompt.text)
    }

}
