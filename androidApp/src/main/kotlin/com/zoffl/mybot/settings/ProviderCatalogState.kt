package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class ProviderCatalogState {
    private val mutableCatalog = MutableStateFlow<ProviderCatalog?>(null)
    val catalog = mutableCatalog.asStateFlow()
    var version = 0L
        private set

    fun receive(catalog: ProviderCatalog) {
        mutableCatalog.value = catalog
        version++
    }
    fun publish(catalog: ProviderCatalog, responseVersion: Long): Result<ProviderCatalog, String> {
        if (responseVersion == version) mutableCatalog.value = catalog
        return mutableCatalog.value?.let { Result.Success(it) } ?: Result.Failure("Provider settings stopped.")
    }
    fun disconnected(message: String) {
        mutableCatalog.update { it?.copy(refreshing = false, refreshError = if (it.refreshing) message else it.refreshError) }
    }
}
