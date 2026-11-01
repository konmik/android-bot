package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun interface ConversationSessionFactory {
    operator fun invoke(directory: File?, id: String, cwd: String): ConversationSession
}

fun interface RuntimeRetention {
    suspend operator fun invoke(): Result<AutoCloseable, String>
}

fun interface SessionIdleWaiter {
    suspend operator fun invoke(millis: Long)
}

fun interface DeleteScheduledDirectory {
    suspend operator fun invoke(cwd: String): Result<Unit, String>
}

data class ProjectSessionRegistryState(val ids: Set<String> = emptySet(), val revision: Long = 0)

class ProjectSessionRegistry(
    private val createSession: ConversationSessionFactory,
    private val waitForIdle: SessionIdleWaiter,
    private val dispatcher: CoroutineDispatcher,
    private val idleTimeoutMillis: Long = 900_000,
) {
    private val entries = ConcurrentHashMap<String, ProjectSession>()
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(ProjectSessionRegistryState())
    val state = mutableState.asStateFlow()

    fun context(id: String): Result<ProjectSession, String> = entries[id]?.let { Result.Success(it) }
        ?: Result.Failure("The chat context is unavailable.")

    suspend fun resolve(location: SessionLocation): Result<ProjectSession, String> = mutex.withLock {
        if (idleTimeoutMillis <= 0) return@withLock Result.Failure("The idle timeout must be positive.")
        entries[location.id]?.let { return@withLock Result.Success(it) }
        val entry = ProjectSession(location, createSession, waitForIdle, idleTimeoutMillis, dispatcher)
        entries[location.id] = entry
        mutableState.value = ProjectSessionRegistryState(entries.keys.toSet(), mutableState.value.revision + 1)
        Result.Success(entry)
    }

    fun sessions(): List<ProjectSession> = entries.values.toList()

    suspend fun remove(ids: Set<String>) = withContext(NonCancellable) {
        mutex.withLock {
            var removed = false
            for (id in ids) {
                val entry = entries[id] ?: continue
                entry.retire()
                entries.remove(id, entry)
                removed = true
            }
            if (removed) mutableState.value = ProjectSessionRegistryState(entries.keys.toSet(), mutableState.value.revision + 1)
        }
    }
}
