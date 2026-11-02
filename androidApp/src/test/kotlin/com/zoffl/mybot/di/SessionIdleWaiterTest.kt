package com.zoffl.mybot.di

import com.zoffl.mybot.stateful.projects.SessionIdleWaiter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.dsl.koinApplication

@OptIn(ExperimentalCoroutinesApi::class)
class SessionIdleWaiterTest {
    @Test
    fun theConfiguredIdleWaitUsesTheRequestedDelayAndTheCallersCancellation() = runTest {
        val container = koinApplication { modules(sharedModule()) }
        try {
            val wait = container.koin.get<SessionIdleWaiter>()
            val completed = launch { wait(60_000) }
            runCurrent()
            advanceTimeBy(59_999)
            runCurrent()
            assertFalse(completed.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(completed.isCompleted)
            val cancelled = launch { wait(60_000) }
            runCurrent()
            cancelled.cancel()
            runCurrent()
            assertTrue(cancelled.isCompleted)
            assertTrue(cancelled.isCancelled)
        } finally {
            container.close()
        }
    }
}
