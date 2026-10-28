package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
) {
    val canCreateProject: Boolean get() = projectName.isNotBlank() && projectFolder.isNotBlank()
}

internal class AppViewModel(private val savedState: SavedStateHandle, private val service: AppStateService) : ViewModel() {
    private val mutableState = MutableStateFlow(AppUiState(
        newProject = savedState["new-project"] ?: false,
        projectName = savedState["project-name"] ?: "",
        projectFolder = savedState["project-folder"] ?: "",
    ))
    val state = mutableState.asStateFlow()
    val appState = service.state
    private val ui get() = mutableState.value
    private var projectChangeJob: Job? = null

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

    suspend fun loadProviders(load: suspend () -> ProviderCatalog) {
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

    suspend fun openChatRequest(request: ChatNavigationRequest,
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
            return Destination.Main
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
            update(ui.copy(openedChat = null))
            projectChangeJob?.cancel()
            dismissNewProject()
        }
    }
}
