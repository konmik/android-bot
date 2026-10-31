package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatActions
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.device.DeviceState
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.SearchState
import com.zoffl.mybot.search.SearchSettings
import com.zoffl.mybot.settings.ProviderState
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderSessionState
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class TestComponentState(
    val chat: ChatState = ChatState(),
    val projects: ProjectsState = ProjectsState(),
    val searchSettings: SearchState = Readiness.Loading,
    val provider: ProviderState = Readiness.Loading,
    val device: DeviceState = Readiness.NotSetUp,
    val credentialStatus: CredentialStatus = Readiness.NotSetUp,
)

fun readyProvider(): ProviderState {
    val model = AvailableModel("fixture", "model", "Model")
    val catalog = ProviderCatalog(providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(model), defaultModel = model.ref)
    return Readiness.Ready(ProviderSessionState(catalog, model))
}

fun readySearch(engine: String = "fixture"): SearchState =
    Readiness.Ready(SearchPreferences(SearchSettings(engines = setOf(engine)), engine))

class TestComponents(initial: TestComponentState = TestComponentState()) {
    val sessions = MutableStateFlow(ProjectSessionsState(chat = initial.chat, projects = initial.projects))
    val providers = MutableStateFlow(initial.provider)
    val device = MutableStateFlow(initial.device)
    val credentials = MutableStateFlow(initial.credentialStatus)
    val search = MutableStateFlow(initial.searchSettings)

    fun snapshot() = TestComponentState(sessions.value.chat, sessions.value.projects, search.value,
        providers.value, device.value, credentials.value)

    fun update(transform: (TestComponentState) -> TestComponentState) {
        val next = transform(snapshot())
        sessions.value = sessions.value.copy(chat = next.chat, projects = next.projects)
        providers.value = next.provider
        device.value = next.device
        credentials.value = next.credentialStatus
        search.value = next.searchSettings
    }
}

fun createChatViewModel(saved: SavedStateHandle, sessionId: String?, components: TestComponents,
    projectId: String? = null, actions: ChatActions) =
    ChatViewModel(saved, sessionId, components.sessions, components.providers, components.device,
        components.credentials, components.search, projectId, actions)

fun createChatRouteViewModel(components: TestComponents, projectId: String?, sessions: ChatProjects,
    loadSearch: suspend () -> Result<Unit, String>, saved: SavedStateHandle = SavedStateHandle(),
    search: StateFlow<SearchState> = components.search) =
    ChatRouteViewModel(components.providers, components.device, components.credentials, search,
        projectId, sessions, loadSearch, saved)

fun createNewProjectViewModel(saved: SavedStateHandle, components: TestComponents, create: CreateProject) =
    NewProjectViewModel(saved, components.providers, components.device, components.credentials, components.search, create)
