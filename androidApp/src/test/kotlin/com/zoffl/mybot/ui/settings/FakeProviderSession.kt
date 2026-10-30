package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.settings.*
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

class FakeProviderSession : ProviderSession {
    val auth = MutableStateFlow(ProviderAuthState())
    override val catalog = MutableStateFlow<ProviderCatalog?>(null)
    override val working = MutableStateFlow(false)
    var loadAction: suspend () -> Result<ProviderCatalog, String> = { Result.Success(catalog.value ?: ProviderCatalog()) }
    var queryAction: suspend (ProviderQuery) -> Result<ProviderCatalog, String> = { Result.Success(catalog.value?.copy(scope = it.scope ?: "scoped") ?: ProviderCatalog(scope = it.scope ?: "scoped")) }
    var loginAction: suspend (String, String) -> Result<ProviderCatalog, String> = { _, _ -> awaitCancellation() }
    var saveAction: suspend (ModelRef) -> Result<ProviderCatalog, String> = { Result.Success(catalog.value ?: ProviderCatalog()) }
    var refreshAction: suspend () -> Result<ProviderCatalog, String> = { Result.Success(catalog.value ?: ProviderCatalog()) }
    val queries = mutableListOf<ProviderQuery>()
    val responses = mutableListOf<Pair<String, String>>()
    override suspend fun load() = catalog.value?.let { Result.Success(it) } ?: loadAction().also { if (it is Result.Success) catalog.value = it.value }
    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> { queries.add(query); return queryAction(query) }
    override suspend fun refresh() = refreshAction()
    override suspend fun setDefault(model: ModelRef) = saveAction(model).also { if (it is Result.Success) catalog.value = it.value }
    override fun login(provider: String, method: String): ProviderLogin = object : ProviderLogin {
        override val state = auth
        private var job: Job? = null
        override suspend fun run(): Result<ProviderCatalog, String> {
            job = currentCoroutineContext()[Job]
            return loginAction(provider, method)
        }
        override fun respond(promptId: String, value: String): Result<Unit, String> { responses.add(promptId to value); return Result.Success(Unit) }
        override fun close() { job?.cancel() }
    }
}
