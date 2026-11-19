package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

class DefaultChatRoute(
    private val readiness: SetupReadiness,
    private val sessions: ProjectChats,
    private val search: StoredWebSearch,
    savedState: SavedStateHandle,
    private val scope: CoroutineScope,
    private val routeId: String,
) {
    private val projectFolder = savedState.get<String>("project-folder")
    private val mutableState = MutableStateFlow(ChatRouteState(routeId = routeId))
    val state = mutableState.asStateFlow()
    private val draftCommands = Mutex()
    private var openProjectJob: Job? = null
    private var setupWasReady = false

    init {
        scope.launch {
            readiness.state.collect { setup ->
                if (setup is SetupReady) setupWasReady = true
                else if (setupWasReady || setup is SetupPartial && setup.permissions.missing.isNotEmpty()) {
                    openProjectJob?.cancel()
                    mutableState.update { it.copy(setupRequired = true, isOpeningProject = false) }
                }
            }
        }
    }

    suspend fun acquireDraftCommand() = draftCommands.lock()

    fun releaseDraftCommand() = draftCommands.unlock()

    fun resume() {
        if (state.value.setupRequired) return
        openProjectJob?.cancel()
        mutableState.update { it.copy(isOpeningProject = true, error = null) }
        openProjectJob = scope.launch {
            try {
                search.load().getOrElse { message -> mutableState.update { it.copy(isOpeningProject = false, error = message) }; return@launch }
                readiness.awaitReady()
                val cwd = sessions.select(projectFolder).getOrElse { message -> mutableState.update { it.copy(isOpeningProject = false, error = message) }; return@launch }
                currentCoroutineContext().ensureActive()
                if (state.value.setupRequired) return@launch
                mutableState.update { it.copy(cwd = cwd, isOpeningProject = false, error = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(isOpeningProject = false, error = error.message ?: "Could not open the project.") }
            }
        }
    }
}
