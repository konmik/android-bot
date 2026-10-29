package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.result.assertSuccess

import com.zoffl.mybot.settings.ProviderSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderSessionsTest {
    @Test
    fun serviceLifetimeIncludesEveryIndependentOperationAndClosingOneKeepsTheOtherAlive() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val clients = mutableListOf<FakeProviderSession>()
        val sessions = ProviderSessions { FakeProviderSession().also(clients::add) }
        try {
            val first = sessions.open().assertSuccess()
            val second = sessions.open().assertSuccess()
            clients[0].working.value = true; clients[1].working.value = true; runCurrent()
            assertTrue(sessions.working.value)
            first.close(); runCurrent()
            assertTrue(clients[0].closed); assertFalse(clients[1].closed); assertTrue(sessions.working.value)
            clients[1].working.value = false; runCurrent()
            assertFalse(sessions.working.value)
            sessions.setUiVisible(true)
            assertTrue(clients[1].visible)
            second.close(); runCurrent()
            assertTrue(clients[1].closed); assertFalse(sessions.working.value)
        } finally { sessions.close(); Dispatchers.resetMain() }
    }
}
