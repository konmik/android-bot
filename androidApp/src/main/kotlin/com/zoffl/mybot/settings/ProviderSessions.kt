package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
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
class ProviderSessions constructor(private val create: () -> ProviderSession) : AutoCloseable {
    constructor(context: suspend () -> Result<ProviderContext, String>, connectionFactory: ProviderConnectionFactory) :
        this({ ProviderModelsClient(context, openConnection = connectionFactory) })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val clients = mutableMapOf<ProviderSession, Boolean>()
    private val mutableWorking = MutableStateFlow(false)
    val working = mutableWorking.asStateFlow()
    private var visible = false

    fun open(): Result<ProviderSession, String> {
        if (!scope.isActive) return Result.Failure("Provider sessions are closed.")
        val client = create()
        client.setUiVisible(visible)
        lateinit var handle: ProviderSession
        val observation = scope.launch(start = CoroutineStart.LAZY) {
            client.working.collect { clients[handle] = it; updateWorking() }
        }
        handle = object : ProviderSession by client {
            override fun close() {
                observation.cancel()
                client.close()
                clients.remove(this)
                updateWorking()
            }
        }
        clients[handle] = false
        observation.start()
        return Result.Success(handle)
    }

    fun setUiVisible(value: Boolean) {
        visible = value
        clients.keys.toList().forEach { it.setUiVisible(value) }
    }

    private fun updateWorking() { mutableWorking.value = clients.values.any { it } }

    override fun close() {
        clients.keys.toList().forEach { it.close() }
        scope.cancel()
    }
}
