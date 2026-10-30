package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ProviderCatalogSnapshot(val catalog: ProviderCatalog? = null, val version: Long = 0L)

class ProviderCatalogState {
    private val mutableState = MutableStateFlow(ProviderCatalogSnapshot())
    val state = mutableState.asStateFlow()

    fun receive(catalog: ProviderCatalog) {
        mutableState.update { it.copy(catalog = catalog, version = it.version + 1) }
    }
    fun publish(catalog: ProviderCatalog, responseVersion: Long): Result<ProviderCatalog, String> {
        mutableState.update { if (responseVersion == it.version) it.copy(catalog = catalog) else it }
        return mutableState.value.catalog?.let { Result.Success(it) } ?: Result.Failure("Provider settings stopped.")
    }
    fun disconnected(message: String) {
        mutableState.update { snapshot -> snapshot.copy(catalog = snapshot.catalog?.let { it.copy(refreshing = false, refreshError = if (it.refreshing) message else it.refreshError) }) }
    }
}
