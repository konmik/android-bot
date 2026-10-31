package com.zoffl.mybot.settings

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderStateTest {
    @Test
    fun refreshedCatalogWinsOverAnOlderRequestResponse() {
        val repository = ProviderCatalogRepository()
        val responseVersion = repository.state.value.version
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "fresh", "Fresh")))
        repository.publish(refreshed)
        repository.publish(ProviderCatalog(), responseVersion)
        assertEquals(refreshed, repository.state.value.catalog)
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() {
        val repository = ProviderCatalogRepository()
        val models = listOf(AvailableModel("provider", "model", "Model"))
        repository.publish(ProviderCatalog(models = models, refreshing = true))
        repository.disconnected("Disconnected")
        assertEquals(models, repository.state.value.catalog?.models)
        assertFalse(repository.state.value.catalog!!.refreshing)
        assertEquals("Disconnected", repository.state.value.catalog?.refreshError)
        repository.publish(ProviderCatalog(models = models), repository.state.value.version)
        assertNull(repository.state.value.catalog?.refreshError)
    }

    @Test
    fun closedAuthenticationIgnoresLatePrompts() {
        var authentication = ProviderAuthState(running = true)
        val event = buildJsonObject {
            put("type", "auth_prompt")
            putJsonObject("prompt") {
                put("id", "prompt")
                put("type", "secret")
                put("message", "Key")
            }
        }
        authentication = authentication.receive(event)
        assertEquals("prompt", authentication.prompt?.id)
        authentication = ProviderAuthState()
        authentication = authentication.receive(event)
        assertNull(authentication.prompt)
        assertFalse(authentication.running)
    }
}
