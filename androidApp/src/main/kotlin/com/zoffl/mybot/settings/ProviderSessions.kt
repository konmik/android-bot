package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.ui.AppStateService

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import androidx.annotation.MainThread

interface ProviderSession : AutoCloseable {
    val auth: StateFlow<ProviderAuthState>
    val catalog: StateFlow<ProviderCatalog?>
    val failure: StateFlow<String?>
    val working: StateFlow<Boolean>
    fun setUiVisible(visible: Boolean)
    suspend fun load(): Result<ProviderCatalog, String>
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String>
    suspend fun refresh(): Result<ProviderCatalog, String>
    fun cancelRefresh()
    fun cancelRequests()
    suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String>
    suspend fun login(provider: String, method: String): Result<ProviderCatalog, String>
    fun respond(promptId: String, value: String): Result<Unit, String>
    fun cancelAuth()
}

@MainThread
class ProviderSessions constructor(private val state: AppStateService, private val create: () -> ProviderSession) : AutoCloseable {
    constructor(state: AppStateService, context: suspend () -> Result<ProviderContext, String>, connectionFactory: ProviderConnectionFactory) :
        this(state, { ProviderModelsClient(context, openConnection = connectionFactory) })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handles = mutableSetOf<Handle>()
    private val mutableWorking = MutableStateFlow(false)
    val working = mutableWorking.asStateFlow()
    private var visible = false
    private var client: ProviderSession? = null
    private var cached: ProviderCatalog? = state.state.value.providerCatalog
    private var loading: Deferred<Result<ProviderCatalog, String>>? = null
    private var authenticating: Handle? = null
    private var refreshing: Handle? = null
    private var revision = 0L
    private var canonicalRevision = 0L

    fun open(): Result<ProviderSession, String> {
        if (!scope.isActive) return Result.Failure("Provider sessions are closed.")
        return Result.Success(Handle().also(handles::add))
    }

    fun setUiVisible(value: Boolean) {
        visible = value
        client?.setUiVisible(value)
    }

    private fun backend(): ProviderSession {
        client?.let { return it }
        val opened = create()
        client = opened
        opened.setUiVisible(visible)
        scope.launch { opened.working.collect { mutableWorking.value = it } }
        scope.launch { opened.catalog.collect { if (it != null) publish(it) } }
        scope.launch { opened.auth.collect { authenticating?.mutableAuth?.value = it } }
        scope.launch { opened.failure.collect { error ->
            if (error != null) handles.forEach { it.mutableFailure.value = error }
        } }
        return opened
    }

    suspend fun load(): Result<ProviderCatalog, String> {
        if (!scope.isActive) return Result.Failure("Provider sessions are closed.")
        cached?.let { return Result.Success(it) }
        val pending = loading?.takeUnless { it.isCompleted } ?: scope.async(start = CoroutineStart.LAZY) {
            val loaded = backend().load()
            val result = (cached ?: state.state.value.providerCatalog)?.let { Result.Success(it) } ?: loaded
            when (result) {
                is Result.Success -> publish(result.value)
                is Result.Failure -> state.initializeProviders(result)
            }
            result
        }.also { loading = it; it.start() }
        return try { pending.await() } finally { if (pending.isCompleted && loading === pending) loading = null }
    }

    private fun publish(catalog: ProviderCatalog) {
        val changed = cached?.copy(refreshing = false, refreshError = null) != catalog.copy(refreshing = false, refreshError = null)
        if (cached != catalog) canonicalRevision++
        cached = catalog
        if (!catalog.refreshing) refreshing = null
        if (changed) revision++
        state.publishCatalog(catalog)
        handles.toList().forEach { it.receive(catalog, changed) }
    }

    private inner class Handle : ProviderSession {
        val mutableAuth = MutableStateFlow(ProviderAuthState())
        private val retainedAuth = mutableAuth.asStateFlow()
        override val auth = object : StateFlow<ProviderAuthState> by retainedAuth {
            override val value: ProviderAuthState
                get() = if (authenticating === this@Handle) client?.auth?.value ?: retainedAuth.value else retainedAuth.value
        }
        private val mutableCatalog = MutableStateFlow(cached)
        override val catalog = mutableCatalog.asStateFlow()
        val mutableFailure = MutableStateFlow<String?>(null)
        override val failure = mutableFailure.asStateFlow()
        override val working = this@ProviderSessions.working
        private val jobs = mutableSetOf<Job>()
        private var query: ProviderQuery? = null
        private var projection: Job? = null
        private var active = false
        private var closed = false
        private var pendingProjection = false

        private fun project(catalog: ProviderCatalog): ProviderCatalog {
            val shared = cached ?: return catalog
            return catalog.copy(providers = shared.providers, displayModels = shared.displayModels, defaultModel = shared.defaultModel,
                refreshing = shared.refreshing, refreshError = shared.refreshError, selectionError = shared.selectionError)
        }

        private fun updateProjection() {
            if (!pendingProjection || !active || jobs.isNotEmpty()) return
            val requested = query ?: return
            pendingProjection = false
            projection?.cancel()
            projection = scope.launch { query(requested).handleFailure { mutableFailure.value = it } }
        }

        fun receive(catalog: ProviderCatalog, changed: Boolean) {
            if (closed) return
            val current = mutableCatalog.value
            mutableCatalog.value = if (query == null || current == null) catalog else project(current)
            if (changed && active && query != null) pendingProjection = true
            updateProjection()
        }

        private suspend fun operation(action: suspend () -> Result<ProviderCatalog, String>): Result<ProviderCatalog, String> = coroutineScope {
            if (closed || !scope.isActive) return@coroutineScope Result.Failure("Provider settings are closed.")
            val job = async(start = CoroutineStart.LAZY) { action() }
            jobs.add(job)
            mutableFailure.value = null
            try {
                job.start()
                job.await().also { result ->
                    if (result is Result.Success) mutableCatalog.value = if (query == null) result.value else project(result.value)
                    if (result is Result.Failure) mutableFailure.value = result.error
                }
            } finally { jobs.remove(job); updateProjection() }
        }

        override fun setUiVisible(visible: Boolean) = this@ProviderSessions.setUiVisible(visible)

        override suspend fun load(): Result<ProviderCatalog, String> = operation { this@ProviderSessions.load() }

        override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = operation {
            this@ProviderSessions.load().handleFailure { return@operation Result.Failure(it) }
            active = true
            val expected = revision
            val result = backend().query(query)
            currentCoroutineContext().ensureActive()
            if (result is Result.Success) {
                this@Handle.query = query
                pendingProjection = expected != revision
                Result.Success(project(result.value))
            } else result
        }

        override suspend fun refresh(): Result<ProviderCatalog, String> = operation {
            active = true
            if (cached?.refreshing != true) refreshing = this@Handle
            val expected = canonicalRevision
            val result = backend().refresh()
            if (result is Result.Success) {
                val current = if (expected == canonicalRevision) result.value else cached ?: result.value
                publish(current)
                Result.Success(current)
            } else {
                if (refreshing === this@Handle) refreshing = null
                result
            }
        }

        override fun cancelRefresh() {
            if (refreshing === this) { refreshing = null; client?.cancelRefresh() }
        }

        override fun cancelRequests() {
            active = false
            pendingProjection = false
            projection?.cancel()
            projection = null
            jobs.toList().forEach { it.cancel() }
            cancelAuth()
            cancelRefresh()
            mutableFailure.value = null
        }

        override suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String> = operation {
            val expected = canonicalRevision
            val result = backend().setDefault(model)
            if (result is Result.Success) {
                publish(if (expected == canonicalRevision) result.value else cached ?: result.value)
                return@operation Result.Success(project(mutableCatalog.value ?: result.value))
            }
            result
        }

        override suspend fun login(provider: String, method: String): Result<ProviderCatalog, String> = operation {
            if (authenticating != null) return@operation Result.Failure("Authentication is already running.")
            authenticating = this@Handle
            val expected = canonicalRevision
            try {
                val result = backend().login(provider, method)
                if (result is Result.Success) {
                    val current = if (expected == canonicalRevision) result.value else cached ?: result.value
                    publish(current)
                    Result.Success(current)
                } else result
            }
            finally {
                if (authenticating === this@Handle) {
                    client?.let { mutableAuth.value = it.auth.value }
                    authenticating = null
                }
            }
        }

        override fun respond(promptId: String, value: String): Result<Unit, String> =
            if (authenticating === this) backend().respond(promptId, value) else Result.Success(Unit)

        override fun cancelAuth() { if (authenticating === this) client?.cancelAuth() }

        override fun close() {
            if (closed) return
            closed = true
            cancelRequests()
            handles.remove(this)
        }
    }

    override fun close() {
        handles.toList().forEach { it.close() }
        client?.close()
        scope.cancel()
        mutableWorking.value = false
    }
}
