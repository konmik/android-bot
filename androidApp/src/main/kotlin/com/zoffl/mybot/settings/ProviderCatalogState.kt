package com.zoffl.mybot.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class ProviderCatalogState {
    private val mutableCatalog = MutableStateFlow<ProviderCatalog?>(null)
    val catalog = mutableCatalog.asStateFlow()
    private val mutableFailure = MutableStateFlow<String?>(null)
    val failure = mutableFailure.asStateFlow()
    var version = 0L
        private set

    fun clear() { mutableCatalog.value = null }
    fun clearFailure() { mutableFailure.value = null }
    fun receive(catalog: ProviderCatalog) {
        mutableCatalog.value = catalog
        version++
    }
    fun publish(catalog: ProviderCatalog, responseVersion: Long): ProviderCatalog {
        if (responseVersion == version) mutableCatalog.value = catalog
        clearFailure()
        return checkNotNull(mutableCatalog.value)
    }
    fun fail(message: String) { mutableFailure.value = message }
    fun disconnected(message: String) {
        mutableCatalog.update { it?.copy(refreshing = false) }
        fail(message)
    }
}
