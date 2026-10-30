package com.zoffl.mybot.settings

import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderStateTest {
    @Test
    fun refreshedCatalogWinsOverAnOlderRequestResponse() {
        val state = ProviderCatalogState()
        val responseVersion = state.version
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "fresh", "Fresh")))
        state.receive(refreshed)
        assertEquals(refreshed, state.publish(ProviderCatalog(), responseVersion).assertSuccess())
        assertEquals(refreshed, state.catalog.value)
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() {
        val state = ProviderCatalogState()
        val models = listOf(AvailableModel("provider", "model", "Model"))
        state.receive(ProviderCatalog(models = models, refreshing = true))
        state.disconnected("Disconnected")
        assertEquals(models, state.catalog.value?.models)
        assertFalse(state.catalog.value!!.refreshing)
        assertEquals("Disconnected", state.catalog.value?.refreshError)
        state.publish(ProviderCatalog(models = models), state.version).assertSuccess()
        assertNull(state.catalog.value?.refreshError)
    }

    @Test
    fun cancellingAuthenticationRejectsItsGenerationAndAllowsANewAttempt() {
        val authentication = ProviderAuthentication()
        val previous = authentication.generation
        authentication.begin(previous)
        assertTrue(authentication.state.value.running)
        authentication.cancel()
        assertThrows(CancellationException::class.java) { authentication.ensureCurrent(previous) }
        authentication.finish()
        assertFalse(authentication.state.value.running)
        authentication.begin(authentication.generation)
        assertTrue(authentication.state.value.running)
    }

    @Test
    fun closedAuthenticationIgnoresLatePrompts() {
        val authentication = ProviderAuthentication()
        authentication.begin(authentication.generation)
        val event = buildJsonObject {
            put("type", "auth_prompt")
            putJsonObject("prompt") {
                put("id", "prompt")
                put("type", "secret")
                put("message", "Key")
            }
        }
        authentication.receive(event)
        assertEquals("prompt", authentication.state.value.prompt?.id)
        authentication.finish()
        authentication.receive(event)
        assertNull(authentication.state.value.prompt)
        assertFalse(authentication.state.value.running)
    }
}
