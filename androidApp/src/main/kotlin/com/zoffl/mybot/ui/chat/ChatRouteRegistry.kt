package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

data class ChatRouteRegistryState(val routeIds: Set<String> = emptySet())

class ChatRouteRegistry(
    private val readiness: SetupReadiness,
    private val sessions: ProjectChats,
    private val search: StoredWebSearch,
) {
    private class Entry(val route: DefaultChatRoute, val owner: Job)

    private val entries = mutableMapOf<String, Entry>()
    private val lock = Any()
    private val mutableState = MutableStateFlow(ChatRouteRegistryState())
    val state = mutableState.asStateFlow()

    fun create(id: String, savedState: SavedStateHandle, scope: CoroutineScope): DefaultChatRoute = synchronized(lock) {
        entries[id]?.takeIf { it.owner.isActive }?.let { return@synchronized it.route }
        val route = DefaultChatRoute(readiness, sessions, search, savedState, scope, id)
        val entry = Entry(route, scope.coroutineContext.job)
        entries[id] = entry
        mutableState.value = ChatRouteRegistryState(entries.keys.toSet())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally {
                synchronized(lock) {
                    if (entries[id] === entry) {
                        entries.remove(id)
                        mutableState.value = ChatRouteRegistryState(entries.keys.toSet())
                    }
                }
            }
        }
        route
    }

    operator fun get(id: String): Result<DefaultChatRoute, String> = synchronized(lock) {
        val entry = entries[id]?.takeIf { it.owner.isActive } ?: return@synchronized Result.Failure("The chat route is unavailable.")
        Result.Success(entry.route)
    }
}
