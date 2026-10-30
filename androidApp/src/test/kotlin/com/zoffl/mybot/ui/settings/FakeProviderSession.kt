package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.settings.*
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation

class FakeProviderSession : ProviderSession {
    override val auth = MutableStateFlow(ProviderAuthState())
    override val catalog = MutableStateFlow<ProviderCatalog?>(null)
    override val failure = MutableStateFlow<String?>(null)
    override val working = MutableStateFlow(false)
    var loadAction: suspend () -> Result<ProviderCatalog, String> = { Result.Success(catalog.value ?: ProviderCatalog()) }
    var queryAction: suspend (ProviderQuery) -> Result<ProviderCatalog, String> = { Result.Success(catalog.value?.copy(scope = it.scope ?: "scoped") ?: ProviderCatalog(scope = it.scope ?: "scoped")) }
    var loginAction: suspend (String, String) -> Result<ProviderCatalog, String> = { _, _ -> awaitCancellation() }
    var saveAction: suspend (ModelRef) -> Result<ProviderCatalog, String> = { Result.Success(catalog.value ?: ProviderCatalog()) }
    var refreshAction: suspend () -> Result<ProviderCatalog, String> = { Result.Success(catalog.value ?: ProviderCatalog()) }
    var refreshCancellations = 0
    val queries = mutableListOf<ProviderQuery>()
    val responses = mutableListOf<Pair<String, String>>()
    var cancellations = 0
    var closed = false
    var visible = false
    override fun setUiVisible(visible: Boolean) { this.visible = visible }
    override suspend fun load() = loadAction()
    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> { queries.add(query); return queryAction(query) }
    override suspend fun refresh() = refreshAction()
    override fun cancelRefresh() { refreshCancellations++ }
    override fun cancelRequests() { cancellations++ }
    override suspend fun setDefault(model: ModelRef) = saveAction(model)
    override suspend fun login(provider: String, method: String) = loginAction(provider, method)
    override fun respond(promptId: String, value: String): Result<Unit, String> { responses.add(promptId to value); return Result.Success(Unit) }
    override fun cancelAuth() { }
    override fun close() { closed = true }
}
