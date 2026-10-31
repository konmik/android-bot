package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.readiness.Readiness
import kotlinx.coroutines.flow.StateFlow

data class ProviderSessionState(
    val catalog: ProviderCatalog? = null,
    val working: Boolean = false,
    val loading: Boolean = catalog == null,
    val error: String? = null,
) {
    val readiness: Readiness<ProviderCatalog>
        get() = when {
            loading -> Readiness.Loading
            catalog?.authenticatedDefaultModel != null && error == null -> Readiness.Ready(catalog)
            else -> Readiness.NotSetUp
        }
}

interface ProviderSession {
    val state: StateFlow<ProviderSessionState>
    suspend fun load(): Result<ProviderCatalog, String>
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String>
    suspend fun refresh(): Result<ProviderCatalog, String>
    suspend fun setDefault(model: ModelRef): Result<ProviderCatalog, String>
    fun login(provider: String, method: String): ProviderLogin
}

interface ProviderLogin : AutoCloseable {
    val state: StateFlow<ProviderAuthState>
    suspend fun run(): Result<ProviderCatalog, String>
    fun respond(promptId: String, value: String): Result<Unit, String>
}
