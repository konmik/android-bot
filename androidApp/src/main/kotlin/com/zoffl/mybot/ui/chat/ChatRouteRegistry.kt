package com.zoffl.mybot.ui.chat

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

data class ChatRouteRegistryState(val projectFolders: Set<String?> = emptySet())

class ChatRouteRegistry(
    private val readiness: SetupReadiness,
    private val sessions: ProjectChats,
    private val search: StoredWebSearch,
) {
    private class Entry(val route: DefaultChatRoute, val owner: Job)

    private val entries = mutableMapOf<String?, Entry>()
    private val lock = Any()
    private val mutableState = MutableStateFlow(ChatRouteRegistryState())
    val state = mutableState.asStateFlow()

    fun create(projectFolder: String?, scope: CoroutineScope): DefaultChatRoute = synchronized(lock) {
        entries[projectFolder]?.takeIf { it.owner.isActive }?.let { return@synchronized it.route }
        val route = DefaultChatRoute(readiness, sessions, search, projectFolder, scope)
        val entry = Entry(route, scope.coroutineContext.job)
        entries[projectFolder] = entry
        mutableState.value = ChatRouteRegistryState(entries.keys.toSet())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally {
                synchronized(lock) {
                    if (entries[projectFolder] === entry) {
                        entries.remove(projectFolder)
                        mutableState.value = ChatRouteRegistryState(entries.keys.toSet())
                    }
                }
            }
        }
        route
    }

    operator fun get(projectFolder: String?): Result<DefaultChatRoute, String> = synchronized(lock) {
        val entry = entries[projectFolder]?.takeIf { it.owner.isActive } ?: return@synchronized Result.Failure("The chat route is unavailable.")
        Result.Success(entry.route)
    }
}
