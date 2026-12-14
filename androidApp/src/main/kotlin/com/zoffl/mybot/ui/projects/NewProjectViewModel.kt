package com.zoffl.mybot.ui.projects

import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.util.getOrElse

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReady
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

data class NewProjectUiState(
    val projectName: String = "",
    val projectFolder: String = "",
    val projectError: String? = null,
    val saving: Boolean = false,
    val setupRequired: Boolean = false,
    val createdProjectFolder: String? = null,
)

val NewProjectUiState.canCreateProject: Boolean
    get() = projectName.isNotBlank() && projectFolder.isNotBlank()

class NewProjectViewModel(
    private val savedState: SavedStateHandle,
    private val readiness: SetupReadiness,
    private val projects: ProjectChats,
) : ViewModel() {
    private val mutableState = MutableStateFlow(NewProjectUiState(
        projectName = savedState["project-name"] ?: "",
        projectFolder = savedState["project-folder"] ?: "",
    ))
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    init {
        viewModelScope.launch {
            readiness.state.map { it is SetupReady }.distinctUntilChanged().collect { ready ->
                if (!ready) {
                    job?.cancel()
                    update(state.value.copy(setupRequired = true, createdProjectFolder = null))
                }
            }
        }
    }

    private fun update(value: NewProjectUiState) {
        mutableState.value = value
        savedState["project-name"] = value.projectName
        savedState["project-folder"] = value.projectFolder
    }

    fun editProjectName(value: String) = update(state.value.copy(projectName = value))
    fun editProjectFolder(value: String) = update(state.value.copy(projectFolder = value, projectError = null))

    fun create() {
        val draft = state.value
        if (!draft.canCreateProject || draft.saving || draft.setupRequired || !readiness.canProceed()) return
        update(draft.copy(saving = true, projectError = null))
        job = viewModelScope.launch {
            try {
                val project = projects.create(draft.projectName, draft.projectFolder).getOrElse { update(state.value.copy(projectError = it)); return@launch }
                currentCoroutineContext().ensureActive()
                if (readiness.canProceed()) {
                    update(NewProjectUiState(createdProjectFolder = project.folder))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                update(state.value.copy(projectError = error.message ?: "Could not create the project."))
            } finally {
                update(state.value.copy(saving = false))
                job = null
            }
        }
    }

    override fun onCleared() {
        job?.cancel()
    }
}
