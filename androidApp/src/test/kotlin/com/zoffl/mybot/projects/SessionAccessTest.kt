package com.zoffl.mybot.projects

import com.zoffl.mybot.stateful.projects.SessionAccess
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import io.mockk.coEvery
import io.mockk.confirmVerified
import com.zoffl.mybot.stateful.chat.ChatControl
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionAccessTest {
    @Test
    fun stopCanControlScheduledWorkWhileClearCannotResetItsConversation() = runTest {
        val access = SessionAccess()
        val job = Job()
        val operation = mockk<suspend () -> Boolean> { coEvery { this@mockk.invoke() } returns true }
        try {
            access.acquireScheduled(job).assertSuccess()
            assertFalse(access.control(ChatControl.Clear, operation))
            assertTrue(access.control(ChatControl.Stop, operation))
            access.markDeleting()
            assertFalse(access.control(ChatControl.Stop, operation))
        } finally { access.releaseScheduled(job); job.cancel() }
    }

    @Test
    fun steeringCanControlAScheduledRunWithoutAdmittingAnotherPrompt() = runTest {
        val access = SessionAccess()
        val job = Job()
        val steer = mockk<() -> Boolean> { every { this@mockk.invoke() } returns true }
        val send = mockk<() -> Boolean>()
        try {
            access.acquireScheduled(job).assertSuccess()
            assertTrue(access.steer(steer))
            assertFalse(access.send(send))
            verify(exactly = 1) { steer().let { Unit } }
            confirmVerified(steer, send)
        } finally { access.releaseScheduled(job); job.cancel() }
    }

    @Test
    fun steeringCannotEnterDuringBackupDeletionOrAfterRetirement() = runTest {
        val access = SessionAccess()
        val steer = mockk<() -> Boolean>()
        val idle = mockk<() -> Boolean> { every { this@mockk.invoke() } returns true }
        val close = mockk<() -> Unit> { every { this@mockk.invoke() } returns Unit }
        assertTrue(access.prepareBackup(idle))
        assertFalse(access.steer(steer))
        access.finishBackup()
        access.markDeleting()
        assertFalse(access.steer(steer))
        access.retire(close)
        assertFalse(access.steer(steer))
        confirmVerified(steer)
    }

    @Test
    fun aScheduledClaimCannotEnterBetweenTheBackupCheckAndReservation() = runTest {
        val access = SessionAccess()
        val job = Job()
        var claim: Deferred<Result<Unit, String>>? = null
        val idle = mockk<() -> Boolean> {
            every { this@mockk.invoke() } answers {
                claim = async(UnconfinedTestDispatcher(testScheduler)) { access.acquireScheduled(job) }
                true
            }
        }
        try {
            assertTrue(access.prepareBackup(idle))
            assertEquals("The session is unavailable.", requireNotNull(claim).await().assertFailure())
            assertTrue(access.state.value.backingUp)
            assertEquals(0, access.state.value.scheduled)

            access.finishBackup()
            access.acquireScheduled(job).assertSuccess()
            assertEquals(1, access.state.value.scheduled)
            access.releaseScheduled(job)
            assertEquals(0, access.state.value.scheduled)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun deletionRecoveryCannotReopenARetiredSession() = runTest {
        val access = SessionAccess()
        val close = mockk<() -> Unit> { every { this@mockk.invoke() } returns Unit }
        val open = mockk<() -> Result<Unit, String>>()
        val send = mockk<() -> Boolean>()
        val history = mockk<() -> Unit>()
        val job = Job()
        try {
            access.markDeleting()
            access.retire(close)
            access.restore()

            assertEquals(SessionAvailability.Retired, access.state.value.availability)
            access.open(open).assertFailure()
            assertFalse(access.send(send))
            access.loadHistory(history)
            access.acquireScheduled(job).assertFailure()
            verify(exactly = 1) { close() }
            confirmVerified(open, send, history)
        } finally {
            job.cancel()
        }
    }
}
