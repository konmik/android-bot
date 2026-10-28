package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import com.zoffl.mybot.chat.ChatPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class AppUiState(
    val newProject: Boolean = false,
    val openedChat: Destination.Chat? = null,
    val requestedChat: RequestedChat? = null,
)

internal data class RequestedChat(val requestId: String, val destination: Destination)

internal class AppViewModel(private val savedState: SavedStateHandle, private val service: AppStateService) : ViewModel() {
    private val mutableState = MutableStateFlow(AppUiState(
        newProject = savedState["new-project"] ?: false,
    ))
    val state = mutableState.asStateFlow()
    val appState = service.state.stateIn(viewModelScope, SharingStarted.Eagerly, service.state.value)
    private val ui get() = mutableState.value
    private var projectChangeJob: Job? = null
    private var chatRequestJob: Job? = null
    private var chatRequestId: String? = null

    private fun update(value: AppUiState) {
        mutableState.value = value
        savedState["new-project"] = value.newProject
    }

    fun openNewProject() {
        if (service.state.value.readiness.ready) update(ui.copy(newProject = true))
    }

    fun dismissNewProject() = update(ui.copy(newProject = false))

    fun cancelNewProject() {
        if (!service.state.value.changingProject) dismissNewProject()
    }

    fun projectCreated(destination: Destination.Chat) {
        dismissNewProject()
        update(ui.copy(openedChat = destination))
    }

    fun openSettings() {
        service.update { it.copy(
            settingsCatalog = null,
            notice = null, settingsSaving = true,
        ) }
    }

    fun consumeBack() = service.state.value.settingsSaving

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
                service.update { it.copy(notice = error.message ?: "Could not open the project.") }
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
