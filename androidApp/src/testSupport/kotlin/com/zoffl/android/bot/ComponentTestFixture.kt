package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.projects.SessionAvailability

import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.fixtures.mockPermissions

import com.zoffl.android.bot.fixtures.fixtureReadiness
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.availableDefaultModel
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.android.bot.stateful.chat.data

fun fixtureProvider(catalog: ProviderCatalog?): ProviderState {
    if (catalog == null) return Readiness.Loading
    val selected = catalog.availableDefaultModel()
    return if (selected == null) Readiness.Partial(ProviderSetupState.NeedsDefault(catalog = catalog))
        else Readiness.Ready(ProviderSessionState(catalog, selected))
}

fun fixtureDevice(connected: Boolean): DeviceState =
    if (connected) Readiness.Ready(DeviceControlState()) else Readiness.NotSetUp

fun fixtureSearch(defaultEngine: String? = null): SearchState =
    if (defaultEngine == null) Readiness.Partial(SearchSetupState.NeedsDefault(SearchSettings()))
    else Readiness.Ready(SearchPreferences(SearchSettings(listOf(SearchEngine(defaultEngine, defaultEngine, false, false))), defaultEngine))

data class TestComponentState(
    val searchSettings: SearchState = Readiness.Loading,
    val chat: ChatState = ChatState.NotStarted(),
    val projects: ProjectsState = ProjectsState(),
    val providers: ProviderState = Readiness.Loading,
    val device: DeviceState = Readiness.NotSetUp,
    val credentialStatus: CredentialStatus = Readiness.NotSetUp,
    val appVersion: String? = null,
    val permissions: AppPermissionState = AppPermissionState(emptyList()),
)

class TestComponents(initial: TestComponentState = TestComponentState()) {
    val state = MutableStateFlow(initial)
    val providers = MutableStateFlow(initial.providers)
    val device = MutableStateFlow(initial.device)
    val credentials = MutableStateFlow(initial.credentialStatus)
    val search = MutableStateFlow(initial.searchSettings)
    val permissionState = MutableStateFlow(initial.permissions)
    val permissions = mockPermissions(permissionState)
    val readiness = fixtureReadiness(providers, device, credentials, search, Dispatchers.Main.immediate, permissions)
    val sessions = MutableStateFlow(ProjectChatsState(chat = initial.chat, projects = initial.projects))
    val projects = MutableStateFlow(initial.projects)
    private val chats = mutableMapOf<String?, MutableStateFlow<ProjectSessionState>>()

    private fun confirmedEmpty(chat: ChatState): Boolean =
        chat is ChatState.Ready && chat.data.messages.isEmpty() && !chat.data.hasOlderMessages && !chat.data.loadingHistory

    fun chat(cwd: String?): StateFlow<ProjectSessionState> = chats.getOrPut(cwd) {
        val chat = if (sessions.value.chat.data.cwd == cwd) sessions.value.chat else ChatState.NotStarted(ChatConversationData(cwd = cwd))
        MutableStateFlow(ProjectSessionState(id = "fixture", cwd = cwd ?: "/workspace", chat = chat, hasConfirmedEmptyHistory = confirmedEmpty(chat)))
    }

    fun updateSession(cwd: String, suspended: Boolean, scheduledRuns: Int) {
        chat(cwd)
        chats.getValue(cwd).update { it.copy(availability = if (suspended)
            SessionAvailability.Suspended else SessionAvailability.Open, scheduled = scheduledRuns) }
    }

    fun update(transform: (TestComponentState) -> TestComponentState) {
        state.update(transform)
        val current = state.value
        providers.value = current.providers
        device.value = current.device
        credentials.value = current.credentialStatus
        search.value = current.searchSettings
        permissionState.value = current.permissions
        chats[current.chat.data.cwd]?.let { it.value = it.value.copy(chat = current.chat, hasConfirmedEmptyHistory = confirmedEmpty(current.chat)) }
        sessions.value = ProjectChatsState(chat = current.chat, projects = current.projects)
        projects.value = current.projects
    }

    fun publishCatalog(catalog: ProviderCatalog) = update { it.copy(providers = fixtureProvider(catalog)) }

    fun initializeProviders(result: Result<Unit, String>) {
        if (state.value.providers != Readiness.Loading) return
        when (result) {
            is Result.Success -> Unit
            is Result.Failure -> update { it.copy(providers = Readiness.Partial(ProviderSetupState.Failed(error = UiText.Literal(result.error)))) }
        }
    }
}

class ComponentFixtureViewModel(initial: TestComponentState) : ViewModel() {
    val service = TestComponents(initial)
    var previous = initial
}

@Composable
fun rememberComponents(inputs: TestComponentState): TestComponents {
    val fixture = viewModel<ComponentFixtureViewModel> { ComponentFixtureViewModel(inputs) }
    val service = fixture.service
    SideEffect {
        if (inputs != fixture.previous) service.update { current ->
            current.copy(chat = if (inputs.chat != fixture.previous.chat) inputs.chat else current.chat,
                projects = inputs.projects, providers = if (inputs.providers != fixture.previous.providers) inputs.providers else current.providers,
                device = inputs.device, credentialStatus = inputs.credentialStatus, appVersion = inputs.appVersion, permissions = inputs.permissions)
        }
        fixture.previous = inputs
    }
    return service
}
