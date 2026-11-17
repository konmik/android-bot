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

class DefaultChatRoute(
    private val readiness: SetupReadiness,
    private val sessions: ProjectChats,
    private val search: StoredWebSearch,
    private val savedState: SavedStateHandle,
    private val scope: CoroutineScope,
    private val routeId: String,
) {
    private val projectId = savedState.get<String>("project-id")
    private val mutableState = MutableStateFlow(ChatRouteState(routeId = routeId))
    val state = mutableState.asStateFlow()
    private var opening: Job? = null
    private var entered = false

    init {
        scope.launch {
            readiness.state.collect { setup ->
                if (setup is SetupReady) entered = true
                else if (entered || setup is SetupPartial && setup.permissions.missing.isNotEmpty()) {
                    opening?.cancel()
                    mutableState.update { it.copy(setupRequired = true, loading = false) }
                }
            }
        }
    }

    fun resume() {
        if (state.value.setupRequired) return
        opening?.cancel()
        mutableState.update { it.copy(loading = true, error = null) }
        opening = scope.launch {
            try {
                search.load().getOrElse { message -> mutableState.update { it.copy(loading = false, error = message) }; return@launch }
                readiness.awaitReady()
                val id = sessions.select(projectId).getOrElse { message -> mutableState.update { it.copy(loading = false, error = message) }; return@launch }
                currentCoroutineContext().ensureActive()
                if (state.value.setupRequired) return@launch
                savedState["session-id"] = id
                mutableState.update { it.copy(sessionId = id, loading = false, error = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(loading = false, error = error.message ?: "Could not open the project.") }
            }
        }
    }
}
