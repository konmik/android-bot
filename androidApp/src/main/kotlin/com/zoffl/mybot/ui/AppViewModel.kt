package com.zoffl.mybot.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.ui.settings.SettingsPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class AppUiState(
    val settingsPage: SettingsPage = SettingsPage.Home,
    val newProject: Boolean = false,
    val projectName: String = "",
    val projectFolder: String = "",
    val projectError: String? = null,
) {
    val canCreateProject: Boolean get() = projectName.isNotBlank() && projectFolder.isNotBlank()
}

internal class AppViewModel(private val savedState: SavedStateHandle) : ViewModel() {
    var state by mutableStateOf(AppUiState(
        settingsPage = savedState.get<String>("settings-page")?.let(SettingsPage::valueOf) ?: SettingsPage.Home,
        newProject = savedState["new-project"] ?: false,
        projectName = savedState["project-name"] ?: "",
        projectFolder = savedState["project-folder"] ?: "",
    ))
        private set
    private var projectChangeJob: Job? = null

    private fun update(value: AppUiState) {
        state = value
        savedState["settings-page"] = value.settingsPage.name
        savedState["new-project"] = value.newProject
        savedState["project-name"] = value.projectName
        savedState["project-folder"] = value.projectFolder
    }

    fun changeSettingsPage(page: SettingsPage) = update(state.copy(settingsPage = page))
    fun editProjectName(name: String) = update(state.copy(projectName = name))
    fun editProjectFolder(folder: String) = update(state.copy(projectFolder = folder))

    fun openNewProject(service: AppStateService) {
        if (!service.state.value.readiness.ready) return
        update(state.copy(newProject = true, projectName = "", projectFolder = "", projectError = null))
    }

    fun dismissNewProject() {
        update(state.copy(newProject = false, projectName = "", projectFolder = "", projectError = null))
    }

    fun openSettings(page: SettingsPage, service: AppStateService) {
        service.update { it.copy(
            settingsCatalog = if (page == SettingsPage.ScreenCredential) it.settingsCatalog else null,
            notice = null, settingsSaving = true,
        ) }
        changeSettingsPage(page)
    }

    fun consumeBack(destination: Destination, service: AppStateService): Boolean {
        if (service.state.value.settingsSaving) return true
        val parent = state.settingsPage.parent
        if (destination == Destination.Settings && parent != null) {
            changeSettingsPage(parent)
            return true
        }
        return false
    }

    suspend fun updateCatalog(service: AppStateService, action: suspend () -> ProviderCatalog): ProviderCatalog {
        val updated = action()
        currentCoroutineContext().ensureActive()
        service.showCatalog(updated)
        return updated
    }

    suspend fun loadProviders(service: AppStateService, load: suspend () -> ProviderCatalog) {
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

    fun changeProject(scope: CoroutineScope, service: AppStateService,
        action: suspend () -> Destination.Chat, onOpened: (Destination.Chat) -> Unit) {
        if (service.state.value.changingProject || !service.state.value.readiness.ready) return
        service.update { it.copy(changingProject = true) }
        projectChangeJob = scope.launch {
            try {
                if (!service.state.value.readiness.ready) return@launch
                val destination = action()
                currentCoroutineContext().ensureActive()
                if (!service.state.value.readiness.ready) return@launch
                dismissNewProject()
                service.update { it.copy(notice = null) }
                onOpened(destination)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (state.newProject) update(state.copy(projectError = error.message ?: "Could not create the project."))
                else service.update { it.copy(notice = error.message ?: "Could not open the project.") }
            } finally {
                projectChangeJob = null
                service.update { it.copy(changingProject = false) }
            }
        }
    }

    suspend fun openChatRequest(service: AppStateService, request: ChatNavigationRequest,
        select: suspend (String?) -> Unit): Destination? {
        if (!service.state.value.readiness.ready) return null
        service.state.first { !it.changingProject }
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

    fun reconcileDestination(destination: Destination, service: AppStateService, scope: CoroutineScope,
        select: suspend (String?) -> Unit, onOpened: (Destination.Chat) -> Unit, onReset: () -> Unit) {
        val app = service.state.value
        readinessChanged(app.readiness.ready)
        if (destination is Destination.Chat) {
            if (!app.readiness.ready) onReset()
            else if (app.chat.phase == ChatPhase.NotStarted) {
                changeProject(scope, service, { select(destination.projectId); destination }, onOpened)
            }
        }
    }

    fun canDisplayChat(projectId: String?, app: AppState) = app.readiness.ready &&
        (projectId == null || app.projects.projects.any { it.id == projectId })

    fun readinessChanged(ready: Boolean) {
        if (!ready) {
            projectChangeJob?.cancel()
            dismissNewProject()
        }
    }
}
