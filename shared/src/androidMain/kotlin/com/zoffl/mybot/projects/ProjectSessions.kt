package com.zoffl.mybot.projects

import android.app.Application
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.runtime.TermuxConnectionSettings
import com.zoffl.mybot.runtime.EmbeddedLinuxSettings
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ProjectSessions(private val application: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val linuxSettings = runCatching { EmbeddedLinuxSettings.load(application) }
    private val linux = linuxSettings.getOrNull()
    private val connectionSettings = runCatching { if (linux == null) TermuxConnectionSettings.load(application) else null }
    private val termux = connectionSettings.getOrNull()
    private val store = ProjectStore(application, if (linux != null) "linux-projects" else if (termux == null) "projects" else "termux-projects")
    private val mutableProjects = MutableStateFlow(store.load())
    val projects = mutableProjects.asStateFlow()
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val mutex = Mutex()
    @Volatile private var session: ConversationSession? = null
    private var observer: Job? = null
    private val processLock = Any()
    private var closed = false
    private var backingUp = false
    val chatSessionId = linux?.sessionId ?: termux?.sessionId ?: UUID.randomUUID().toString()

    init {
        scope.launch {
            try {
                mutex.withLock { open(mutableProjects.value.selectedId) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutableState.value = ChatState(phase = ChatPhase.Failed, error = error.message ?: "Could not open the project.")
            }
        }
    }

    suspend fun create(name: String, folder: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = mutableProjects.value
            val project = store.create(name, folder, current)
            open(project.id, current.copy(projects = current.projects + project))
            project.id
        }
    }

    suspend fun select(id: String?) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (id != mutableProjects.value.selectedId) open(id)
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = mutableProjects.value
            val project = current.selected ?: return@withLock
            open(project.id, current.copy(projects = current.projects.map {
                if (it.id == project.id) it.copy(sessionId = null) else it
            }))
        }
    }

    private suspend fun open(id: String?, current: ProjectsState = mutableProjects.value) {
        connectionSettings.getOrThrow()
        linuxSettings.getOrThrow()
        val selected = id?.let { selectedId -> current.projects.first { it.id == selectedId } }
        val project = selected?.let { it.copy(sessionId = it.sessionId ?: UUID.randomUUID().toString()) }
        val directory = project?.let { store.directory(it) }
        val next = current.copy(selectedId = id, projects = current.projects.map {
            if (it.id == id) checkNotNull(project) else it
        })
        store.save(next)
        observer?.cancel()
        observer?.join()
        synchronized(processLock) {
            check(!closed) { "The session is closed." }
            session?.close()
            mutableState.value = ChatState()
            mutableProjects.value = next
            val opened = ConversationSession(application, directory, project?.sessionId ?: chatSessionId, termux)
            session = opened
            observer = scope.launch { opened.state.collect { mutableState.value = it } }
        }
    }

    suspend fun backup(action: suspend (ProjectsState) -> String): String = withContext(Dispatchers.IO) {
        check(termux == null) { "Backups for Termux sessions are not available yet." }
        if (!mutex.tryLock()) throw BackupBusyException()
        try {
            synchronized(processLock) {
                check(!closed) { "The session is closed." }
                val phase = session?.state?.value?.phase ?: ChatPhase.Starting
                if (phase == ChatPhase.Starting || phase == ChatPhase.Responding) throw BackupBusyException()
                check(phase == ChatPhase.Ready) { "The session is unavailable. Reopen the project before backing up." }
                backingUp = true
            }
            try {
                action(mutableProjects.value)
            } finally {
                synchronized(processLock) { backingUp = false }
            }
        } finally {
            mutex.unlock()
        }
    }

    fun send(prompt: String) = synchronized(processLock) {
        if (!backingUp && !closed) session?.send(prompt)
    }

    fun close() {
        synchronized(processLock) {
            closed = true
            scope.cancel()
            session?.close()
        }
    }
}
