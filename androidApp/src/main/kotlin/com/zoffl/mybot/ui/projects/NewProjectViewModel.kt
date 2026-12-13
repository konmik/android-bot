package com.zoffl.mybot.ui.projects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class NewProjectUiState(val setupRequired: Boolean = false)

class NewProjectViewModel(
    private val readiness: SetupReadiness,
    private val projects: ProjectChats,
) : ViewModel() {
    val state: StateFlow<NewProjectUiState> = readiness.state
        .map { NewProjectUiState(setupRequired = it !is SetupReady) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, NewProjectUiState(setupRequired = readiness.state.value !is SetupReady))

    suspend fun create(name: String, folder: String): Result<String, String> {
        if (name.isBlank() || folder.isBlank() || !readiness.canProceed()) return Result.Failure("")
        val result = captureResult({ it.message ?: "Could not create the project." }) {
            projects.create(name, folder)
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        if (!readiness.canProceed()) return Result.Failure("")
        return result.map { it.folder }
    }
}
