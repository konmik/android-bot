package com.zoffl.android.bot.settings

import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.working
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderIdleLifecycleTest {
    private val first = AvailableModel("test", "first", "First")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = modelRefOf(first))

    @Test
    fun aCancelledIdleCallbackCannotCloseTheConnectionOwnedByANewerTimer() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                val refreshing = backgroundScope.async { client.refresh().assertSuccess() }
                val command = transport.command()
                transport.respond(command, configured)
                refreshing.await()
                runCurrent()
                advanceTimeBy(1)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(1, transport.closures.get())
                assertEquals(configured, assertProviderPartialCatalog(client))
            } finally { client.close() }
        }
    }

    @Test
    fun cachedWorkCompletedBeforeIdleCollectionResetsTheDeadline() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val query = ProviderQuery(modelSearch = "cached")
                val firstQuery = backgroundScope.async { client.query(query).assertSuccess() }
                transport.respond(transport.command(), configured)
                firstQuery.await()
                runCurrent()
                advanceTimeBy(899_999)
                assertEquals(configured, client.query(query).assertSuccess())
                assertFalse(assertProviderPartial(client).working)
                assertTrue(transport.commands.tryReceive().isFailure)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun briefVisibilityChangesBeforeIdleCollectionResetTheDeadline() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                client.setUiVisible(true)
                client.setUiVisible(false)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun briefCatalogRefreshBeforeIdleCollectionResetsTheDeadline() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                transport.catalog(configured.copy(refreshing = true))
                transport.catalog(configured)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun anExpiredIdleCandidateCannotCloseAfterVisibilityChangesAtTheDeadline() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                client.setUiVisible(true)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(0, transport.closures.get())
                client.setUiVisible(false)
                runCurrent()
                advanceTimeBy(900_000)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun unansweredRequestsFinishExactlyAtTheVirtualTimeout() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                assertEquals("get_catalog", transport.command().getValue("type").jsonPrimitive.content)
                advanceTimeBy(59_999)
                runCurrent()
                assertFalse(pending.isCompleted)
                assertEquals(Readiness.Loading, client.state.value)
                advanceTimeBy(1)
                assertFalse(pending.isCompleted)
                runCurrent()
                assertEquals("Provider operation timed out.", pending.await())
                assertFalse(assertProviderPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun resolvingACommandContextKeepsTheHiddenWorkerActive() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            var contextWaiter: CompletableDeferred<ProviderContext>? = null
            val client = transport.client(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(contextWaiter?.await() ?: ProviderContext())
            } })
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                contextWaiter = CompletableDeferred()
                val query = backgroundScope.async { client.query(ProviderQuery(modelSearch = "waiting")).assertSuccess() }
                client.state.first { current -> current is Readiness.Partial && current.state.working }
                advanceTimeBy(900_000)
                runCurrent()
                assertEquals(0, transport.closures.get())
                contextWaiter.complete(ProviderContext())
                transport.respond(transport.command(), configured)
                assertEquals(configured, query.await())
            } finally { client.close() }
        }
    }

    @Test
    fun anIdleConnectionClosesExactlyAfterFifteenVirtualMinutes() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                assertEquals(0, transport.closures.get())
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    @Test
    fun creatingAndClosingAWorkerDoesNotOpenATransportOrStartAnIdleWait() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            runCurrent()
            client.setUiVisible(true)
            client.setUiVisible(false)
            advanceTimeBy(900_000)
            runCurrent()
            assertEquals(0, transport.connections.get())
            client.close()
            runCurrent()
            assertEquals(Readiness.NotSetUp, client.state.value)
            assertEquals(0, transport.closures.get())
        }
    }

    @Test
    fun closingTheWorkerCancelsItsCurrentIdleWaitAndReleasesTheTransportOnce() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(100_000)
                client.close()
                runCurrent()
                assertEquals(1, transport.closures.get())
                assertEquals(Readiness.NotSetUp, client.state.value)
                advanceTimeBy(900_000)
                runCurrent()
            } finally { client.close() }
            assertEquals(1, transport.closures.get())
        }
    }

    @Test
    fun repeatedHiddenVisibilityNotificationsDoNotExtendTheIdleDeadline() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                client.setUiVisible(false)
                client.setUiVisible(false)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }
}
