package com.zoffl.mybot.projects

import android.app.Application
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.runtime.AgentEnvironment
import com.zoffl.mybot.runtime.AgentRuntime
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.schedule.PromptDispatch
import kotlinx.serialization.json.*
import kotlinx.serialization.encodeToString
import com.zoffl.mybot.serialization.appJson

internal fun interface ConversationSessionFactory {
    operator fun invoke(directory: File?, id: String, cwd: String): ConversationSession
}

class ProjectSessions internal constructor(
    private val application: Application,
    private val idleTimeoutMillis: Long = 900_000,
    private val retainRuntime: suspend () -> AutoCloseable,
    private val createSession: ConversationSessionFactory,
    private val waitForIdle: suspend (Long) -> Unit,
) {
    constructor(application: Application, idleTimeoutMillis: Long = 900_000) : this(
        application, idleTimeoutMillis,
        { AgentEnvironment(application).retain() },
        { directory, id, cwd -> ConversationSession(application, directory, id, linuxDirectory = cwd, origin = if (cwd == "/workspace") com.zoffl.mybot.chat.ConversationOrigin.OpenChat else com.zoffl.mybot.chat.ConversationOrigin.Bot) },
        { delay(it) },
    )
    companion object {
        @Volatile private var instance: ProjectSessions? = null

        fun get(application: Application): ProjectSessions = instance ?: synchronized(this) {
            instance ?: ProjectSessions(application).also {
                com.zoffl.mybot.device.DeviceControl.bindProjects(it)
                instance = it
            }
        }
    }

    private class Entry(val id: String, val directory: File?, val cwd: String) {
        var session: ConversationSession? = null
        var observer: Job? = null
        var idleJob: Job? = null
        var idleVersion = 0L
        var state = ChatState(phase = ChatPhase.NotStarted, sessionId = id)
        var pendingPrompt: ChatPrompt? = null
        var pendingHistory = false
        val turns = Mutex()
        var scheduled = 0
        val jobs = mutableSetOf<Job>()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val environment = AgentEnvironment(application)
    private var identity = runCatching { environment.defaultSessionId() }
    private val store = ProjectStore(application, "linux-projects")
    private val folderFile = android.util.AtomicFile(File(environment.storage.sessions, "folders.json"))
    private val folderIds = if (folderFile.baseFile.exists() || File(folderFile.baseFile.path + ".bak").exists()) {
        folderFile.openRead().use { appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)).toMutableMap() }
    } else mutableMapOf()
    private val mutableProjects = MutableStateFlow(store.load())
    val projects = mutableProjects.asStateFlow()
    private val mutableState = MutableStateFlow(ChatState(phase = ChatPhase.NotStarted))
    val state = mutableState.asStateFlow()
    private val mutableLifecycle = MutableStateFlow(ChatPhase.NotStarted)
    val lifecycle = mutableLifecycle.asStateFlow()
    private val mutex = Mutex()
    private val processLock = Any()
    private val initialized = CompletableDeferred<Unit>()
    private val entries = mutableMapOf<String, Entry>()
    private val deletingSessions = mutableSetOf<String>()
    private var selected: Entry? = null
    private val uiVisible = MutableStateFlow(false)
    private var closed = false
    private var backingUp = false
    val chatSessionId get() = identity.getOrThrow()

    suspend fun providerContext(): com.zoffl.mybot.settings.ProviderContext {
        initialized.await()
        return synchronized(processLock) {
            check(!closed) { "The project session is unavailable." }
            val entry = checkNotNull(selected) { "The project session is unavailable." }
            com.zoffl.mybot.settings.ProviderContext(entry.id, entry.cwd, entry.state.model)
        }
    }


    init {
        require(idleTimeoutMillis > 0)
        scope.launch {
            try {
                mutex.withLock { selectEntry(mutableProjects.value.selectedId) }
                initialized.complete(Unit)
            } catch (error: CancellationException) {
                initialized.completeExceptionally(IllegalStateException("The project session is unavailable.", error))
                throw error
            } catch (error: Exception) {
                initialized.completeExceptionally(error)
                synchronized(processLock) {
                    mutableState.value = ChatState(phase = ChatPhase.Failed, error = error.message ?: "Could not open the project.")
                    updateLifecycle()
                }
            }
        }
        scope.launch {
            uiVisible.collectLatest { visible ->
                if (visible) {
                    var owner: AutoCloseable? = null
                    try {
                        withContext(NonCancellable) { owner = retainRuntime() }
                        awaitCancellation()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        synchronized(processLock) {
                            if (!closed) {
                                mutableState.value = mutableState.value.copy(phase = ChatPhase.Failed,
                                    error = error.message ?: "Could not open the project.")
                                updateLifecycle()
                            }
                        }
                    } finally {
                        owner?.close()
                    }
                }
            }
        }
    }

    fun setUiVisible(visible: Boolean) = synchronized(processLock) {
        if (closed || uiVisible.value == visible) return@synchronized
        uiVisible.value = visible
        if (visible) {
            selected?.takeIf { it.session == null && it.state.phase != ChatPhase.NotStarted }?.let {
                ensureLoaded(it)
                mutableState.value = it.state
            }
        }
        entries.values.forEach { updateIdle(it, touched = true) }
        updateLifecycle()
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
        mutex.withLock { open(id) }
    }

    suspend fun command(args: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        try {
            mutex.withLock {
                synchronized(processLock) { check(!closed) { "The session is closed." } }
                fun text(key: String): String {
                    val value = args[key] as? JsonPrimitive
                    require(value?.isString == true) { "$key must be a string." }
                    return value.content
                }
                fun describe(project: Project) = buildJsonObject {
                    put("id", project.id)
                    put("name", project.name)
                    put("folder", project.folder)
                    put("cwd", "/projects/${project.folder}")
                }
                when (text("operation")) {
                    "list" -> buildJsonObject {
                        put("projects", JsonArray(mutableProjects.value.projects.map(::describe)))
                    }
                    "create" -> synchronized(processLock) {
                        val current = mutableProjects.value
                        val project = store.create(text("name"), text("folder"), current)
                        val next = current.copy(projects = current.projects + project)
                        store.save(next)
                        mutableProjects.value = next
                        buildJsonObject { put("project", describe(project)) }
                    }
                    "delete" -> {
                        val id = text("id")
                        val current = mutableProjects.value
                        val project = current.projects.firstOrNull { it.id == id }
                            ?: throw IllegalArgumentException("Unknown project.")
                        store.checkedDirectory(project)
                        withContext(NonCancellable) {
                            val cwd = "/projects/${project.folder}"
                            val ids = synchronized(processLock) {
                                (listOfNotNull(project.sessionId) + folderIds.filterKeys { it == cwd || it.startsWith("$cwd/") }.values +
                                    entries.values.filter { it.cwd == cwd || it.cwd.startsWith("$cwd/") }.map { it.id }).toSet().also {
                                    deletingSessions.addAll(it)
                                }
                            }
                            try {
                                ScheduleTasks.get(application).deleteForDirectory(cwd)
                                val closing = synchronized(processLock) {
                                    ids.mapNotNull { entries[it] }.map { entry ->
                                        entry.jobs.toList().forEach { it.cancel() }
                                        (entry.id to entry.session).also { unload(entry) }
                                    }
                                }
                                closing.forEach { (sessionId, session) ->
                                    session?.awaitClosed(sessionId)
                                    AgentRuntime.awaitAvailable(sessionId)
                                }
                                synchronized(processLock) {
                                    store.deleteDirectory(project)
                                    ids.forEach { entries.remove(it) }
                                    folderIds.keys.removeAll { it == cwd || it.startsWith("$cwd/") }
                                    saveFolderIds()
                                    val next = current.copy(projects = current.projects.filter { it.id != id },
                                        selectedId = current.selectedId.takeUnless { it == id })
                                    store.save(next)
                                    mutableProjects.value = next
                                    if (current.selectedId == id) open(null, next)
                                    updateLifecycle()
                                }
                            } finally {
                                synchronized(processLock) { deletingSessions.removeAll(ids) }
                            }
                        }
                        buildJsonObject { put("deleted", true); put("id", id) }
                    }
                    else -> throw IllegalArgumentException("Unknown project operation.")
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw DeviceFailure("invalid_arguments", error.message ?: "Invalid project arguments.")
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = mutableProjects.value
            val project = current.selected
            synchronized(processLock) {
                check(!closed) { "The session is closed." }
                if (selected?.scheduled != 0) {
                    mutableState.value = mutableState.value.copy(error = "The chat has scheduled work in progress.")
                    return@synchronized
                }
                selected?.let {
                    entries.remove(it.id)
                    unload(it)
                }
                selected = null
                if (project == null) identity = Result.success(environment.newDefaultSessionId())
                open(project?.id, current.copy(projects = current.projects.map {
                    if (it.id == project?.id) it.copy(sessionId = null) else it
                }))
            }
        }
    }

    private fun open(id: String?, current: ProjectsState = mutableProjects.value) {
        synchronized(processLock) {
            val entry = selectEntry(id, current)
            ensureLoaded(entry)
            mutableState.value = entry.state
            updateIdle(entry, touched = true)
            updateLifecycle()
        }
    }

    private fun selectEntry(id: String?, current: ProjectsState = mutableProjects.value): Entry = synchronized(processLock) {
        check(!closed) { "The session is closed." }
        identity.getOrThrow()
        val project = id?.let { selectedId -> current.projects.first { it.id == selectedId } }
            ?.let { it.copy(sessionId = it.sessionId ?: UUID.randomUUID().toString()) }
        val next = current.copy(selectedId = id, projects = current.projects.map {
            if (it.id == id) checkNotNull(project) else it
        })
        val directory = project?.let { store.directory(it) }
        store.save(next)
        val sessionId = project?.sessionId ?: chatSessionId
        val cwd = project?.let { "/projects/${it.folder}" } ?: "/workspace"
        val entry = entries.getOrPut(sessionId) { Entry(sessionId, directory, cwd) }
        val previous = selected
        selected = entry
        if (previous !== entry && previous != null) updateIdle(previous, touched = true)
        mutableProjects.value = next
        mutableState.value = entry.state
        updateIdle(entry, touched = true)
        updateLifecycle()
        entry
    }

    private fun ensureLoaded(entry: Entry): ConversationSession {
        entry.session?.let {
            if (it.state.value.phase != ChatPhase.Failed) return it
            unload(entry)
        }
        entry.state = entry.state.copy(phase = ChatPhase.Starting, error = null, agentBusy = false)
        val opened = createSession(entry.directory, entry.id, entry.cwd)
        entry.session = opened
        entry.observer = scope.launch {
            opened.state.collect {
                synchronized(processLock) {
                    if (closed || entries[entry.id] !== entry || entry.session !== opened) return@collect
                    val state = opened.state.value
                    entry.state = if (state.phase == ChatPhase.Starting) {
                        entry.state.copy(phase = ChatPhase.Starting, requiresDeviceControlAccess = state.requiresDeviceControlAccess)
                    } else state.copy(sessionId = entry.id)
                    if (state.phase == ChatPhase.Ready && !state.agentBusy) {
                        entry.pendingPrompt?.let { prompt ->
                            if (opened.send(prompt.text, prompt.images)) entry.pendingPrompt = null
                            entry.state = opened.state.value.copy(sessionId = entry.id)
                        }
                        if (entry.pendingHistory) {
                            entry.pendingHistory = false
                            opened.loadOlder()
                            entry.state = opened.state.value.copy(sessionId = entry.id)
                        }
                    } else if (state.phase == ChatPhase.Failed) {
                        entry.pendingPrompt?.let { entry.state = entry.state.copy(rejectedPrompt = it) }
                        entry.pendingPrompt = null
                        entry.pendingHistory = false
                    }
                    if (selected === entry) mutableState.value = entry.state
                    updateIdle(entry)
                    updateLifecycle()
                }
            }
        }
        return opened
    }

    private fun folderEntry(cwd: String): Entry {
        val current = mutableProjects.value
        val project = current.projects.firstOrNull { cwd == "/projects/${it.folder}" }
        val id = when {
            cwd == "/workspace" -> chatSessionId
            project != null -> {
                val assigned = project.copy(sessionId = project.sessionId ?: UUID.randomUUID().toString())
                val next = current.copy(projects = current.projects.map { if (it.id == project.id) assigned else it })
                store.save(next)
                mutableProjects.value = next
                checkNotNull(assigned.sessionId)
            }
            else -> folderIds[cwd] ?: UUID.randomUUID().toString().also {
                folderIds[cwd] = it
                saveFolderIds()
            }
        }
        return entries.getOrPut(id) { Entry(id, project?.let(store::directory), cwd) }
    }

    private fun saveFolderIds() {
        val output = folderFile.startWrite()
        try {
            output.write(appJson.encodeToString(folderIds.toMap()).toByteArray(Charsets.UTF_8))
            folderFile.finishWrite(output)
        } catch (error: Exception) {
            folderFile.failWrite(output)
            throw error
        }
    }

    suspend fun run(cwd: String, prompt: String, dispatch: PromptDispatch): String? {
        require(prompt.isNotBlank()) { "Enter a prompt." }
        require(cwd.startsWith('/') && '\\' !in cwd && cwd.split('/').none { it == "." || it == ".." }) { "Invalid folder path." }
        val normalizedCwd = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
        initialized.await()
        val context = currentCoroutineContext()
        val job = checkNotNull(context[Job])
        val entry = mutex.withLock {
            synchronized(processLock) {
                check(!closed && !backingUp) { "The session is unavailable." }
                folderEntry(normalizedCwd).also {
                    check(it.id !in deletingSessions) { "The folder is being deleted." }
                    it.scheduled++
                    it.jobs.add(job)
                    updateIdle(it, touched = true)
                }
            }
        }
        try {
            return entry.turns.withLock {
                var submitted: ConversationSession? = null
                try {
                    val opened = synchronized(processLock) {
                        context.ensureActive()
                        check(!closed && entry.id !in deletingSessions && entries[entry.id] === entry) { "The session is unavailable." }
                        ensureLoaded(entry)
                    }
                    while (submitted == null) {
                        val ready = opened.state.first { it.phase == ChatPhase.Failed || (it.phase == ChatPhase.Ready && !it.agentBusy && !it.selectingModel && !it.loadingHistory) }
                        check(ready.phase != ChatPhase.Failed) { ready.error ?: "Pi could not start." }
                        synchronized(processLock) {
                            context.ensureActive()
                            check(entry.session === opened && entry.id !in deletingSessions) { "The session is unavailable." }
                            val state = opened.state.value
                            if (entry.pendingPrompt == null && state.phase == ChatPhase.Ready && !state.agentBusy && !state.selectingModel && !state.loadingHistory) {
                                if (dispatch(entry.id) { opened.send(prompt, origin = com.zoffl.mybot.chat.ConversationOrigin.Scheduled) }) {
                                    submitted = opened
                                    entry.state = opened.state.value.copy(sessionId = entry.id)
                                    if (selected === entry) mutableState.value = entry.state
                                    updateLifecycle()
                                }
                            }
                        }
                        if (submitted == null) delay(1)
                    }
                    val done = opened.state.first { it.phase == ChatPhase.Failed || (it.phase == ChatPhase.Ready && !it.agentBusy) }
                    check(done.phase == ChatPhase.Ready && done.error == null) { done.error ?: "Pi failed." }
                    done.messages.lastOrNull()?.text?.takeLast(16384)
                } finally {
                    val closing = synchronized(processLock) {
                        val opened = submitted
                        val interrupted = opened != null && entry.session === opened &&
                            (opened.state.value.phase == ChatPhase.Responding || opened.state.value.agentBusy)
                        if (interrupted) {
                            unload(entry)
                            entry.state = entry.state.copy(phase = ChatPhase.Ready, agentBusy = false,
                                activity = com.zoffl.mybot.chat.PiActivity.Idle, requiresDeviceControlAccess = false)
                            if (selected === entry) mutableState.value = entry.state
                        }
                        opened.takeIf { interrupted }
                    }
                    closing?.awaitClosed(entry.id)
                }
            }
        } finally {
            synchronized(processLock) {
                entry.scheduled--
                entry.jobs.remove(job)
                updateIdle(entry, touched = true)
                updateLifecycle()
            }
        }
    }

    private fun idle(entry: Entry): Boolean {
        val state = entry.session?.state?.value ?: return false
        return !uiVisible.value && state.phase in setOf(ChatPhase.Ready, ChatPhase.Failed) &&
            !state.agentBusy && !state.loadingHistory && !state.selectingModel &&
            entry.pendingPrompt == null && !entry.pendingHistory && entry.scheduled == 0
    }

    private fun updateIdle(entry: Entry, touched: Boolean = false) {
        if (touched || !idle(entry)) {
            entry.idleVersion++
            entry.idleJob?.cancel()
            entry.idleJob = null
        }
        if (idle(entry) && entry.idleJob == null) {
            val opened = entry.session
            val version = entry.idleVersion
            entry.idleJob = scope.launch {
                waitForIdle(idleTimeoutMillis)
                synchronized(processLock) {
                    if (entry.idleVersion != version) return@synchronized
                    if (!closed && !backingUp && entries[entry.id] === entry && entry.session === opened && idle(entry)) {
                        unload(entry)
                        updateLifecycle()
                    } else if (entries[entry.id] === entry && entry.session === opened) {
                        entry.idleJob = null
                        updateIdle(entry)
                    }
                }
            }
        }
    }

    private fun unload(entry: Entry) {
        entry.idleVersion++
        entry.idleJob?.cancel()
        entry.idleJob = null
        entry.observer?.cancel()
        entry.observer = null
        val opened = entry.session
        entry.session = null
        opened?.close()
    }

    private fun updateLifecycle() {
        val states = entries.values.mapNotNull { it.session?.state?.value }
        mutableLifecycle.value = when {
            states.any { it.phase == ChatPhase.Responding || it.agentBusy || it.selectingModel || it.loadingHistory } -> ChatPhase.Responding
            states.any { it.phase == ChatPhase.Starting } -> ChatPhase.Starting
            states.any { it.phase == ChatPhase.Ready } -> ChatPhase.Ready
            states.any { it.phase == ChatPhase.Failed } -> ChatPhase.Failed
            else -> mutableState.value.phase
        }
    }

    suspend fun backup(action: suspend (ProjectsState) -> String): String = withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) throw BackupBusyException()
        try {
            synchronized(processLock) {
                check(!closed) { "The session is closed." }
                if (environment.hasClosingSessions() || entries.values.any {
                    val state = it.session?.state?.value
                    it.scheduled > 0 || it.pendingPrompt != null || it.pendingHistory || state?.phase == ChatPhase.Starting ||
                        state?.phase == ChatPhase.Responding || state?.agentBusy == true || state?.loadingHistory == true
                }) throw BackupBusyException()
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

    fun send(prompt: String, images: List<ChatImage> = emptyList()): Boolean = synchronized(processLock) {
        if (backingUp || closed || (prompt.isBlank() && images.isEmpty())) return@synchronized false
        val entry = selected ?: return@synchronized false
        if (entry.id in deletingSessions) return@synchronized false
        if (entry.pendingPrompt != null || entry.scheduled > 0) return@synchronized false
        val opened = ensureLoaded(entry)
        val phase = opened.state.value.phase
        when {
            phase == ChatPhase.Starting -> entry.pendingPrompt = ChatPrompt(prompt, images.toList())
            phase == ChatPhase.Ready && opened.send(prompt, images) -> Unit
            else -> return@synchronized false
        }
        entry.state = if (phase == ChatPhase.Starting) entry.state else opened.state.value.copy(sessionId = entry.id)
        mutableState.value = entry.state
        updateIdle(entry, touched = true)
        updateLifecycle()
        true
    }

    suspend fun selectModel(model: com.zoffl.mybot.settings.ModelRef, persist: Boolean = false) {
        val session = synchronized(processLock) {
            check(!backingUp && !closed) { "The session is unavailable." }
            val entry = checkNotNull(selected) { "Open a chat first." }
            check(entry.id !in deletingSessions) { "The session is unavailable." }
            check(entry.scheduled == 0) { "The chat has scheduled work in progress." }
            ensureLoaded(entry).also { updateIdle(entry, touched = true) }
        }
        session.selectModel(model, persist)
    }

    fun loadOlder() = synchronized(processLock) {
        if (backingUp || closed) return@synchronized
        val entry = selected ?: return@synchronized
        if (entry.id in deletingSessions) return@synchronized
        val opened = ensureLoaded(entry)
        if (opened.state.value.phase == ChatPhase.Starting) entry.pendingHistory = true
        else opened.loadOlder()
        updateIdle(entry, touched = true)
    }

    fun close() {
        synchronized(processLock) {
            if (closed) return
            closed = true
            initialized.completeExceptionally(IllegalStateException("The project session is unavailable."))
            entries.values.flatMap { it.jobs }.forEach { it.cancel() }
            entries.values.forEach(::unload)
            entries.clear()
            scope.cancel()
        }
    }
}
