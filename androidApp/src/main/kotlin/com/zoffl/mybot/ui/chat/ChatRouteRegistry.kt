package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

class ChatRouteRegistry {
    private class Entry(val route: DefaultChatRoute, val owner: Job)

    private val entries = mutableMapOf<String, Entry>()
    private val lock = Any()

    fun create(id: String, scope: CoroutineScope, create: () -> DefaultChatRoute): DefaultChatRoute = synchronized(lock) {
        entries[id]?.takeIf { it.owner.isActive }?.let { return@synchronized it.route }
        val route = create()
        val entry = Entry(route, scope.coroutineContext.job)
        entries[id] = entry
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { synchronized(lock) { if (entries[id] === entry) entries.remove(id) } }
        }
        route
    }

    operator fun get(id: String): Result<DefaultChatRoute, String> = synchronized(lock) {
        val entry = entries[id]?.takeIf { it.owner.isActive }
            ?: return@synchronized Result.Failure("The chat route is unavailable.")
        Result.Success(entry.route)
    }
}
