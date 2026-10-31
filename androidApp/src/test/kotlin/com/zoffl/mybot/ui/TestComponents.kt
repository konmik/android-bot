package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatActions
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.search.SearchPreferences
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
    val searchSettings: SearchPreferences = SearchPreferences(),
    val modelReady: Boolean = false,
    val deviceControlConnected: Boolean = false,
    val credentialStatus: CredentialStatus = CredentialStatus.Missing,
)

class TestComponents(initial: TestComponentState = TestComponentState()) {
    val sessions = MutableStateFlow(ProjectSessionsState(chat = initial.chat, projects = initial.projects))
    val providers = MutableStateFlow(providerState(initial.modelReady))
    val device = MutableStateFlow(DeviceControlState(connected = initial.deviceControlConnected))
    val credentials = MutableStateFlow(initial.credentialStatus)
    val search = MutableStateFlow(initial.searchSettings)

    fun snapshot() = TestComponentState(sessions.value.chat, sessions.value.projects, search.value,
        providers.value.readiness is Readiness.Ready, device.value.connected, credentials.value)

    fun update(transform: (TestComponentState) -> TestComponentState) {
        val next = transform(snapshot())
        sessions.value = sessions.value.copy(chat = next.chat, projects = next.projects)
        providers.value = providerState(next.modelReady)
        device.value = device.value.copy(connected = next.deviceControlConnected)
        credentials.value = next.credentialStatus
        search.value = next.searchSettings
    }

    private fun providerState(ready: Boolean): ProviderSessionState {
        if (!ready) return ProviderSessionState()
        val model = AvailableModel("fixture", "model", "Model")
        val catalog = ProviderCatalog(providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
            models = listOf(model), defaultModel = model.ref)
        return ProviderSessionState(catalog = catalog, loading = false)
    }
}

fun createChatViewModel(saved: SavedStateHandle, sessionId: String?, components: TestComponents,
    projectId: String? = null, actions: ChatActions) =
    ChatViewModel(saved, sessionId, components.sessions, components.providers, components.device,
        components.credentials, components.search, projectId, actions)

fun createChatRouteViewModel(components: TestComponents, projectId: String?, sessions: ChatProjects,
    loadSearch: suspend () -> Result<SearchPreferences, String>, saved: SavedStateHandle = SavedStateHandle(),
    search: StateFlow<SearchPreferences> = components.search) =
    ChatRouteViewModel(components.providers, components.device, components.credentials, search,
        projectId, sessions, loadSearch, saved)

fun createNewProjectViewModel(saved: SavedStateHandle, components: TestComponents, create: CreateProject) =
    NewProjectViewModel(saved, components.providers, components.device, components.credentials, components.search, create)
