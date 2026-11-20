package com.zoffl.mybot.ui.chat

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
    private val projectFolder: String?,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ChatRouteState())
    val state = mutableState.asStateFlow()
    private val draftCommands = Mutex()
    private var setupWasReady = false
    private val openProjectJob: Job = scope.launch {
        try {
            val searchSettings = search.load()
            currentCoroutineContext().ensureActive()
            searchSettings.getOrElse { message -> mutableState.update { it.copy(isOpeningProject = false, error = message) }; return@launch }
            readiness.awaitReady()
            val selection = sessions.select(projectFolder)
            currentCoroutineContext().ensureActive()
            val cwd = selection.getOrElse { message -> mutableState.update { it.copy(isOpeningProject = false, error = message) }; return@launch }
            if (state.value.setupRequired) return@launch
            mutableState.update { it.copy(cwd = cwd, isOpeningProject = false, error = null) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            mutableState.update { it.copy(isOpeningProject = false, error = error.message ?: "Could not open the project.") }
        }
    }

    init {
        scope.launch {
            readiness.state.collect { setup ->
                if (setup is SetupReady) setupWasReady = true
                else if (setupWasReady || setup is SetupPartial && setup.permissions.missing.isNotEmpty()) {
                    openProjectJob.cancel()
                    mutableState.update { it.copy(setupRequired = true, isOpeningProject = false) }
                }
            }
        }
    }

    suspend fun acquireDraftCommand() = draftCommands.lock()

    fun releaseDraftCommand() = draftCommands.unlock()
}
