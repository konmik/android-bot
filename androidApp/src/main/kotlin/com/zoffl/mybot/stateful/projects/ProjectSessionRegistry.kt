package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.AgentEnvironment
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.chat.ConversationOrigin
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



class ConversationSessionFactory(
    private val environment: AgentEnvironment,
    private val deviceControl: AndroidDeviceControl,
    private val reservations: AgentRuntimeReservations,
    private val ioDispatcher: CoroutineDispatcher,
) {
    operator fun invoke(directory: File?, id: String, cwd: String): ConversationSession {
        val origin = if (cwd == "/workspace") ConversationOrigin.OpenChat else ConversationOrigin.Bot
        val lane = ioDispatcher.limitedParallelism(1)
        val device = ConversationDeviceLease(deviceControl, origin, lane)
        val gateway = PiSessionGateway(reservations, ioDispatcher) {
            device.connect { owner -> environment.open(directory, id, owner, cwd) }
        }
        return ConversationSession(gateway, device, lane, origin)
    }
}



data class ProjectSessionRegistryState(val ids: Set<String> = emptySet(), val revision: Long = 0)

class ProjectSessionRegistry(
    private val createSession: ConversationSessionFactory,
    private val dispatcher: CoroutineDispatcher,
) {
    private val entries = ConcurrentHashMap<String, ProjectSession>()
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(ProjectSessionRegistryState())
    val state = mutableState.asStateFlow()

    fun context(id: String): Result<ProjectSession, String> = entries[id]?.let { Result.Success(it) }
        ?: Result.Failure("The chat context is unavailable.")

    suspend fun resolve(location: SessionLocation): Result<ProjectSession, String> = mutex.withLock {
        entries[location.id]?.let { return@withLock Result.Success(it) }
        val access = SessionAccess()
        val conversation = ConversationLifecycle(location, createSession, access, dispatcher)
        val entry = ProjectSession(location, conversation, access, dispatcher)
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
