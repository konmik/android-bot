package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class AppUiState(
    val newProject: Boolean = false,
    val projectName: String = "",
    val projectFolder: String = "",
    val projectError: String? = null,
    val openedChat: Destination.Chat? = null,
    val requestedChat: RequestedChat? = null,
) {
    val canCreateProject: Boolean get() = projectName.isNotBlank() && projectFolder.isNotBlank()
}

internal data class RequestedChat(val requestId: String, val destination: Destination)

internal class AppViewModel(private val savedState: SavedStateHandle, private val service: AppStateService) : ViewModel() {
    private val mutableState = MutableStateFlow(AppUiState(
        newProject = savedState["new-project"] ?: false,
        projectName = savedState["project-name"] ?: "",
        projectFolder = savedState["project-folder"] ?: "",
    ))
    val state = mutableState.asStateFlow()
    val appState = service.state.stateIn(viewModelScope, SharingStarted.Eagerly, service.state.value)
    private val ui get() = mutableState.value
    private var projectChangeJob: Job? = null
    private var providerLoadJob: Job? = null
    private var chatRequestJob: Job? = null
    private var chatRequestId: String? = null

    fun bindChatActions(actions: com.zoffl.mybot.ui.chat.ChatActions) = service.bindChatActions(actions)

    override fun onCleared() {
        service.clearChatActions()
    }

    private fun update(value: AppUiState) {
        mutableState.value = value
        savedState["new-project"] = value.newProject
        savedState["project-name"] = value.projectName
        savedState["project-folder"] = value.projectFolder
    }

    fun editProjectName(name: String) = update(ui.copy(projectName = name))
    fun editProjectFolder(folder: String) = update(ui.copy(projectFolder = folder))

    fun openNewProject() {
        if (!service.state.value.readiness.ready) return
        update(ui.copy(newProject = true, projectName = "", projectFolder = "", projectError = null))
    }

    fun dismissNewProject() {
        update(ui.copy(newProject = false, projectName = "", projectFolder = "", projectError = null))
    }

    fun cancelNewProject() {
        if (!service.state.value.changingProject) dismissNewProject()
    }

    fun createProject(action: CreateProject) {
        val draft = ui
        if (!draft.newProject || !draft.canCreateProject) return
        changeProject { Destination.Chat(action(draft.projectName, draft.projectFolder)) }
    }

    fun openSettings() {
        service.update { it.copy(
            settingsCatalog = null,
            notice = null, settingsSaving = true,
        ) }
    }

    fun consumeBack() = service.state.value.settingsSaving

    suspend fun updateCatalog(action: suspend () -> ProviderCatalog): ProviderCatalog {
        val updated = action()
        currentCoroutineContext().ensureActive()
        service.showCatalog(updated)
        return updated
    }

    fun loadProviders(load: suspend () -> ProviderCatalog) {
        if (service.state.value.modelReadiness != ModelReadiness.Loading) {
            providerLoadJob?.cancel()
            return
        }
        if (providerLoadJob?.isActive == true) return
        providerLoadJob = viewModelScope.launch { loadProviderCatalog(load) }
    }

    private suspend fun loadProviderCatalog(load: suspend () -> ProviderCatalog) {
        if (service.state.value.modelReadiness != ModelReadiness.Loading) return
        try {
            val loaded = load()
            currentCoroutineContext().ensureActive()
            if (service.state.value.modelReadiness == ModelReadiness.Loading) service.publishCatalog(loaded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (service.state.value.modelReadiness == ModelReadiness.Loading) {
                service.update { it.copy(notice = error.message ?: "Could not load provider settings.") }
            }
        }
    }

    fun changeProject(action: suspend () -> Destination.Chat) {
        if (service.state.value.changingProject || !service.state.value.readiness.ready) return
        service.update { it.copy(changingProject = true) }
        projectChangeJob = viewModelScope.launch {
            try {
                if (!service.state.value.readiness.ready) return@launch
                val destination = action()
                currentCoroutineContext().ensureActive()
                if (!service.state.value.readiness.ready) return@launch
                dismissNewProject()
                service.update { it.copy(notice = null) }
                update(ui.copy(openedChat = destination))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (ui.newProject) update(ui.copy(projectError = error.message ?: "Could not create the project."))
                else service.update { it.copy(notice = error.message ?: "Could not open the project.") }
            } finally {
                projectChangeJob = null
                service.update { it.copy(changingProject = false) }
            }
        }
    }

    fun openChatRequest(request: ChatNavigationRequest, select: suspend (String?) -> Unit) {
        if (!service.state.value.readiness.ready || chatRequestId == request.id) return
        chatRequestJob?.cancel()
        chatRequestId = request.id
        update(ui.copy(requestedChat = null))
        chatRequestJob = viewModelScope.launch {
            try {
                val destination = selectRequestedChat(request, select) ?: return@launch
                update(ui.copy(requestedChat = RequestedChat(request.id, destination)))
            } finally {
                if (chatRequestId == request.id && ui.requestedChat?.requestId != request.id) chatRequestId = null
            }
        }
    }

    fun consumeRequestedChat(result: RequestedChat) {
        if (ui.requestedChat == result) {
            update(ui.copy(requestedChat = null))
            if (chatRequestId == result.requestId) chatRequestId = null
        }
    }

    private suspend fun selectRequestedChat(request: ChatNavigationRequest,
        select: suspend (String?) -> Unit): Destination? {
        update(ui.copy(openedChat = null))
        if (!service.state.value.readiness.ready) return null
        service.state.first { !it.changingProject }
        update(ui.copy(openedChat = null))
        if (!service.state.value.readiness.ready) return null
        service.update { it.copy(changingProject = true) }
        try {
            select(request.projectId)
            currentCoroutineContext().ensureActive()
            if (!service.state.value.readiness.ready) return null
            dismissNewProject()
            service.update { it.copy(notice = null, settingsSaving = false) }
            return Destination.Chat(request.projectId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            service.update { it.copy(settingsSaving = false, notice = error.message ?: "Could not open the project.") }
            return Destination.Main()
        } finally {
            service.update { it.copy(changingProject = false) }
        }
    }

    fun reconcileDestination(destination: Destination,
        select: suspend (String?) -> Unit, onReset: () -> Unit) {
        val app = service.state.value
        readinessChanged(app.readiness.ready)
        if (destination is Destination.Chat) {
            if (!app.readiness.ready) onReset()
            else if (app.chat.phase == ChatPhase.NotStarted) {
                changeProject { select(destination.projectId); destination }
            }
        }
    }

    fun consumeOpenedChat(destination: Destination.Chat) {
        if (ui.openedChat == destination) update(ui.copy(openedChat = null))
    }

    fun canDisplayChat(projectId: String?, app: AppState) = app.readiness.ready &&
        (projectId == null || app.projects.projects.any { it.id == projectId })

    fun readinessChanged(ready: Boolean) {
        if (!ready) {
            update(ui.copy(openedChat = null, requestedChat = null))
            chatRequestJob?.cancel()
            chatRequestId = null
            projectChangeJob?.cancel()
            dismissNewProject()
        }
    }
}
