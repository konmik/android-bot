package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.settings.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.awaitCancellation

class FakeProviderSession : ProviderSession {
    override val auth = MutableStateFlow(ProviderAuthState())
    override val catalog = MutableStateFlow<ProviderCatalog?>(null)
    override val failure = MutableStateFlow<String?>(null)
    override val working = MutableStateFlow(false)
    var loadAction: suspend () -> ProviderCatalog = { catalog.value ?: ProviderCatalog() }
    var queryAction: suspend (ProviderQuery) -> ProviderCatalog = { catalog.value?.copy(scope = it.scope ?: "scoped") ?: ProviderCatalog(scope = it.scope ?: "scoped") }
    var loginAction: suspend (String, String) -> ProviderCatalog = { _, _ -> awaitCancellation() }
    var saveAction: suspend (ModelRef) -> ProviderCatalog = { catalog.value ?: ProviderCatalog() }
    val queries = mutableListOf<ProviderQuery>()
    val responses = mutableListOf<Pair<String, String>>()
    var cancellations = 0
    var closed = false
    var visible = false
    override fun setUiVisible(visible: Boolean) { this.visible = visible }
    override suspend fun load() = loadAction()
    override suspend fun query(query: ProviderQuery): ProviderCatalog { queries.add(query); return queryAction(query) }
    override suspend fun refresh() = catalog.value ?: ProviderCatalog()
    override fun cancelRefresh() { }
    override fun cancelRequests() { cancellations++ }
    override suspend fun setDefault(model: ModelRef) = saveAction(model)
    override suspend fun login(provider: String, method: String) = loginAction(provider, method)
    override fun respond(promptId: String, value: String) { responses.add(promptId to value) }
    override fun cancelAuth() { }
    override fun close() { closed = true }
}
