package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.util.AppDispatchers
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private val IDLE_TIMEOUT = BuildConfig.CHAT_SESSION_IDLE_TIMEOUT_SECONDS.seconds

class ChatSessionRepository(
    private val gateway: PiGateway,
    private val dispatchers: AppDispatchers,
) {
    private val sessions = mutableMapOf<String, Entry>()

    fun getOrCreate(project: String): ChatSession = synchronized(sessions) {
        val entry = sessions.getOrPut(project) { createEntry(project) }
        if (entry.collectors == 0) rescheduleShutdown(project, entry)
        entry.session
    }

    private fun createEntry(project: String): Entry {
        val scope = CoroutineScope(dispatchers.io + SupervisorJob())
        val session = ChatSession(project, gateway, scope) { delta ->
            updateCollectors(project, scope, delta)
        }
        return Entry(session, scope)
    }

    private fun updateCollectors(project: String, scope: CoroutineScope, delta: Int) {
        synchronized(sessions) {
            val entry = activeEntry(project, scope) ?: return
            val updated = entry.copy(collectors = entry.collectors + delta)
            if (updated.collectors == 0) {
                rescheduleShutdown(project, updated)
            } else {
                cancelShutdown(project, updated)
            }
        }
    }

    private fun activeEntry(project: String, scope: CoroutineScope): Entry? {
        val entry = sessions[project] ?: return null
        return if (entry.scope === scope) entry else null
    }

    private fun rescheduleShutdown(project: String, entry: Entry) {
        entry.shutdownJob?.cancel()
        val shutdownJob = entry.scope.launch {
            delay(IDLE_TIMEOUT)
            shutdownIfCurrent(project, entry.scope, coroutineContext.job)
        }
        sessions[project] = entry.copy(shutdownJob = shutdownJob)
    }

    private fun cancelShutdown(project: String, entry: Entry) {
        entry.shutdownJob?.cancel()
        sessions[project] = entry.copy(shutdownJob = null)
    }

    private fun shutdownIfCurrent(project: String, scope: CoroutineScope, job: Job) {
        synchronized(sessions) {
            if (sessions[project]?.shutdownJob !== job) return
            sessions.remove(project)
            scope.cancel()
        }
    }

    private data class Entry(
        val session: ChatSession,
        val scope: CoroutineScope,
        val collectors: Int = 0,
        val shutdownJob: Job? = null,
    )
}
