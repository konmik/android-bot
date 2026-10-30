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
        val responseVersion = state.state.value.version
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "fresh", "Fresh")))
        state.receive(refreshed)
        assertEquals(refreshed, state.publish(ProviderCatalog(), responseVersion).assertSuccess())
        assertEquals(refreshed, state.state.value.catalog)
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() {
        val state = ProviderCatalogState()
        val models = listOf(AvailableModel("provider", "model", "Model"))
        state.receive(ProviderCatalog(models = models, refreshing = true))
        state.disconnected("Disconnected")
        assertEquals(models, state.state.value.catalog?.models)
        assertFalse(state.state.value.catalog!!.refreshing)
        assertEquals("Disconnected", state.state.value.catalog?.refreshError)
        state.publish(ProviderCatalog(models = models), state.state.value.version).assertSuccess()
        assertNull(state.state.value.catalog?.refreshError)
    }

    @Test
    fun cancellingAuthenticationRejectsItsGenerationAndAllowsANewAttempt() {
        val authentication = ProviderAuthentication()
        val previous = authentication.state.value.generation
        authentication.begin(previous)
        assertTrue(authentication.state.value.running)
        authentication.cancel()
        assertThrows(CancellationException::class.java) { authentication.ensureCurrent(previous) }
        authentication.finish()
        assertFalse(authentication.state.value.running)
        authentication.begin(authentication.state.value.generation)
        assertTrue(authentication.state.value.running)
    }

    @Test
    fun closedAuthenticationIgnoresLatePrompts() {
        val authentication = ProviderAuthentication()
        authentication.begin(authentication.state.value.generation)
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
