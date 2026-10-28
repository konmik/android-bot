package com.zoffl.mybot.ui.projects

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.Destination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal data class NewProjectUiState(
    val projectName: String = "",
    val projectFolder: String = "",
    val projectError: String? = null,
) {
    val canCreateProject: Boolean get() = projectName.isNotBlank() && projectFolder.isNotBlank()
}

internal class NewProjectViewModel(
    private val savedState: SavedStateHandle,
    private val service: AppStateService,
) : ViewModel() {
    val appState = service.state
    private val mutableState = MutableStateFlow(NewProjectUiState(
        projectName = savedState["project-name"] ?: "",
        projectFolder = savedState["project-folder"] ?: "",
    ))
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    init {
        viewModelScope.launch {
            service.state.map { it.readiness.ready }.distinctUntilChanged().collect { ready ->
                if (!ready) job?.cancel()
            }
        }
    }

    private fun update(value: NewProjectUiState) {
        mutableState.value = value
        savedState["project-name"] = value.projectName
        savedState["project-folder"] = value.projectFolder
    }

    fun editProjectName(value: String) = update(state.value.copy(projectName = value))
    fun editProjectFolder(value: String) = update(state.value.copy(projectFolder = value))

    fun create(action: CreateProject, onCreated: (Destination.Chat) -> Unit) {
        val draft = state.value
        if (!draft.canCreateProject || service.state.value.changingProject || !service.state.value.readiness.ready) return
        service.update { it.copy(changingProject = true) }
        job = viewModelScope.launch {
            try {
                val id = action(draft.projectName, draft.projectFolder)
                currentCoroutineContext().ensureActive()
                if (service.state.value.readiness.ready) {
                    service.update { it.copy(notice = null) }
                    update(NewProjectUiState())
                    onCreated(Destination.Chat(id))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                update(state.value.copy(projectError = error.message ?: "Could not create the project."))
            } finally {
                service.update { it.copy(changingProject = false) }
                job = null
            }
        }
    }

    override fun onCleared() {
        job?.cancel()
    }
}
