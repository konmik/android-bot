package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ProjectChatsState(
    val projects: ProjectsState,
    val chat: ChatState,
    val lifecycle: ChatPhase? = null,
    val error: String? = null,
    val closing: Boolean = false,
)

private fun projectChatsState(projects: ProjectsState, registry: ProjectSessionRegistryState, error: String?): ProjectChatsState {
    val selectedId = projects.projects.firstOrNull { it.id == projects.selectedId }?.sessionId
        ?: if (projects.selectedId == null) projects.chatSessionId.getOrElse { null } else null
    val chat = selectedId?.let { registry.sessions[it]?.chat } ?: ChatState(phase = ChatPhase.NotStarted, sessionId = selectedId)
    val activity = when {
        registry.sessions.values.any { it.activity == ChatPhase.Starting } -> ChatPhase.Starting
        registry.closing || registry.sessions.values.any { it.activity == ChatPhase.Responding } -> ChatPhase.Responding
        else -> null
    }
    return ProjectChatsState(projects, chat, activity, error ?: projects.error, registry.closing)
}

class ProjectChats(
    private val repository: StoredProjectRepository,
    private val registry: ProjectSessionRegistry,
    dispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val selection = Mutex()
    private val failure = MutableStateFlow<String?>(null)
    val state = combine(repository.state, registry.state, failure, ::projectChatsState)
        .stateIn(scope, SharingStarted.Eagerly, projectChatsState(repository.state.value, registry.state.value, failure.value))

    fun context(id: String): Result<ProjectSession, String> = registry.context(id)

    suspend fun select(projectId: String?): Result<String, String> = selection.withLock {
        val location = repository.select(projectId).getOrElse { failure.value = it; return@withLock Result.Failure(it) }
        open(location)
    }

    suspend fun restoreSelected(): Result<String, String> = selection.withLock {
        registry.activate().getOrElse { return@withLock Result.Failure(it) }
        val location = repository.selectedLocation().getOrElse { failure.value = it; return@withLock Result.Failure(it) }
        open(location)
    }

    private suspend fun open(location: SessionLocation): Result<String, String> {
        val conversation = registry.resolve(location).getOrElse { failure.value = it; return Result.Failure(it) }
        conversation.open().getOrElse { failure.value = it; return Result.Failure(it) }
        failure.value = null
        return Result.Success(location.id)
    }

    suspend fun providerContext(): Result<ProviderContext, String> {
        val location = repository.selectedLocation().getOrElse { return Result.Failure(it) }
        val model = registry.context(location.id).getOrElse { null }?.state?.value?.chat?.model
        return Result.Success(ProviderContext(location.id, location.cwd, model))
    }

    suspend fun unload(): Result<Unit, String> = registry.unloadAll()
}
