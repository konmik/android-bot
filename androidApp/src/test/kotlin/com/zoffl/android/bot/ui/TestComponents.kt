package com.zoffl.android.bot.ui

import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.fixtures.mockPermissions

import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.gateway.chat.CameraCaptures
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.every

import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.fixtures.fixtureChat
import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.fixtures.mockVirtualScreenPreview
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import android.net.Uri
import com.zoffl.android.bot.gateway.chat.ChatImage
import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.ui.projects.NewProjectViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.zoffl.android.bot.stateful.chat.data

data class TestComponentState(
    val chat: ChatState = ChatState.NotStarted(),
    val projects: ProjectsState = ProjectsState(),
    val searchSettings: SearchState = Readiness.Loading,
    val provider: ProviderState = Readiness.Loading,
    val device: DeviceState = Readiness.NotSetUp,
    val credentialStatus: CredentialStatus = Readiness.NotSetUp,
    val permissions: AppPermissionState = AppPermissionState(emptyList()),
)

fun readyProvider(): ProviderState {
    val model = AvailableModel("fixture", "model", "Model")
    val catalog = ProviderCatalog(providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(model), defaultModel = modelRefOf(model))
    return Readiness.Ready(ProviderSessionState(catalog, model))
}

fun readySearch(engine: String = "fixture"): SearchState =
    Readiness.Ready(SearchPreferences(SearchSettings(listOf(SearchEngine(engine, engine, false, false))), engine))

class TestComponents(initial: TestComponentState = TestComponentState(), dispatcher: CoroutineDispatcher = Dispatchers.Unconfined) {
    val sessions = MutableStateFlow(ProjectChatsState(chat = initial.chat, projects = initial.projects))
    val providers = MutableStateFlow(initial.provider)
    val device = MutableStateFlow(initial.device)
    val credentials = MutableStateFlow(initial.credentialStatus)
    val search = MutableStateFlow(initial.searchSettings)
    val permissionState = MutableStateFlow(initial.permissions)
    val permissions = mockPermissions(permissionState)
    val readiness = fixtureReadiness(providers, device, credentials, search, dispatcher, permissions)
    private val chats = mutableMapOf<String?, MutableStateFlow<ProjectSessionState>>()

    fun chat(cwd: String?): StateFlow<ProjectSessionState> = chats.getOrPut(cwd) {
        MutableStateFlow(ProjectSessionState(id = "fixture", cwd = cwd ?: "/workspace", chat = if (sessions.value.chat.data.cwd == cwd) sessions.value.chat else ChatState.NotStarted(ChatConversationData(cwd = cwd))))
    }

    fun updateChat(cwd: String?, transform: (ChatState) -> ChatState) {
        val current = chat(cwd).value.chat
        chats.getValue(cwd).value = chats.getValue(cwd).value.copy(chat = transform(current))
    }

    fun snapshot() = TestComponentState(sessions.value.chat, sessions.value.projects, search.value,
        providers.value, device.value, credentials.value, permissionState.value)

    fun update(transform: (TestComponentState) -> TestComponentState) {
        val next = transform(snapshot())
        chats[next.chat.data.cwd]?.let { it.value = it.value.copy(chat = next.chat) }
        sessions.value = sessions.value.copy(chat = next.chat, projects = next.projects)
        providers.value = next.provider
        device.value = next.device
        credentials.value = next.credentialStatus
        search.value = next.searchSettings
        permissionState.value = next.permissions
    }
}

fun createChatViewModel(saved: SavedStateHandle, cwd: String?, components: TestComponents,
    actions: ProjectSession,
    dictation: Dictation = Dictation(mockk<SpeechGateway> {
        every { events } returns emptyFlow()
        coEvery { isAvailable() } returns Result.Success(false)
        coEvery { cancel() } returns Result.Success(Unit)
    }, components.permissions, AppDispatchers()),
    chat: Result<StateFlow<ProjectSessionState>, String> = Result.Success(components.chat(cwd)),
    importAttachment: suspend (Uri) -> Result<ChatImage, String> = { Result.Failure("No image import in this fixture") },
    cameraCaptures: CameraCaptures = CameraCaptures(mockk(), mockDispatchers(Dispatchers.Unconfined)),
    virtualScreenPreview: VirtualScreenPreview = mockVirtualScreenPreview()) =
    fixtureChat(saved, cwd, components.sessions, actions, chat, dictation, importAttachment, cameraCaptures, virtualScreenPreview = virtualScreenPreview)

fun createNewProjectViewModel(components: TestComponents, projects: ProjectChats) =
    NewProjectViewModel(components.readiness, projects, mockAnalyticsTracker())
