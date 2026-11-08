package com.zoffl.mybot.settings

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.receive

class ProviderStateTest {
    @Test
    fun aQueryReplyFromBeforeACatalogueRefreshCannotBeReusedAsCurrentRows() {
        val repository = ProviderCatalogRepository()
        val context = ProviderContext(sessionId = "project")
        val query = ProviderQuery(modelSearch = "model")
        val previous = ProviderCatalog(models = listOf(AvailableModel("provider", "old", "Old")))
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "new", "New")))
        repository.setActiveSource("source")
        repository.publish(previous)
        val requestedVersion = repository.state.value.version
        repository.publish(refreshed)
        assertEquals(previous, repository.acceptReply("source", context, query, previous, requestedVersion).assertSuccess())
        assertEquals(refreshed, repository.state.value.catalog)
        assertNull(repository.reuseCachedQuery(context, query))
        repository.acceptReply("source", context, query, refreshed, repository.state.value.version).assertSuccess()
        assertEquals(refreshed, repository.reuseCachedQuery(context, query))
    }

    @Test
    fun replacingTheProviderConnectionRejectsRepliesFromItsPreviousSource() {
        val repository = ProviderCatalogRepository()
        val current = ProviderCatalog(models = listOf(AvailableModel("provider", "current", "Current")))
        repository.setActiveSource("previous")
        repository.publish(current)
        val requestedVersion = repository.state.value.version
        repository.setActiveSource("replacement")
        repository.acceptReply("previous", ProviderContext(), null, ProviderCatalog(), requestedVersion).assertFailure()
        assertEquals(current, repository.state.value.catalog)
        repository.acceptReply("replacement", ProviderContext(), null, current, requestedVersion).assertSuccess()
        assertEquals(current, repository.state.value.catalog)
    }

    @Test
    fun cachedQueriesFollowRefreshStatusButAreInvalidatedByChangedModels() {
        val repository = ProviderCatalogRepository()
        val context = ProviderContext()
        val query = ProviderQuery(modelSearch = "first")
        val model = AvailableModel("provider", "first", "First")
        val catalog = ProviderCatalog(models = listOf(model))
        repository.setActiveSource("source")
        repository.publish(catalog)
        repository.acceptReply("source", context, query, catalog, repository.state.value.version).assertSuccess()
        repository.acceptReply("source", context, null, catalog, repository.state.value.version).assertSuccess()
        assertEquals(catalog, repository.reuseCachedQuery(context, query))
        repository.publish(catalog.copy(refreshing = true))
        assertEquals(catalog.copy(refreshing = true), repository.reuseCachedQuery(context, query))
        repository.markDisconnected("Refresh interrupted")
        assertEquals(catalog.copy(refreshError = "Refresh interrupted"), repository.reuseCachedQuery(context, query))
        repository.publish(catalog.copy(models = listOf(model.copy(modelId = "second"))))
        assertNull(repository.reuseCachedQuery(context, query))
    }

    @Test
    fun refreshedCatalogWinsOverAnOlderRequestResponse() {
        val repository = ProviderCatalogRepository()
        repository.setActiveSource("source")
        val responseVersion = repository.state.value.version
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "fresh", "Fresh")))
        repository.publish(refreshed)
        repository.acceptReply("source", ProviderContext(), null, ProviderCatalog(), responseVersion).assertSuccess()
        assertEquals(refreshed, repository.state.value.catalog)
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() {
        val repository = ProviderCatalogRepository()
        val models = listOf(AvailableModel("provider", "model", "Model"))
        repository.publish(ProviderCatalog(models = models, refreshing = true))
        repository.markDisconnected("Disconnected")
        assertEquals(models, repository.state.value.catalog?.models)
        assertFalse(repository.state.value.catalog!!.refreshing)
        assertEquals("Disconnected", repository.state.value.catalog?.refreshError)
        repository.setActiveSource("next")
        repository.acceptReply("next", ProviderContext(), null, ProviderCatalog(models = models), repository.state.value.version).assertSuccess()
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
