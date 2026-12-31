package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.ScreenUnlock
import com.zoffl.android.bot.gateway.device.UnlockConfirmation
import com.zoffl.android.bot.gateway.device.UnlockPhase
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.handler.device.HiddenAppUnlockHandler
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenAppUnlockHandlerTest {
    @Test
    fun unlocksAuthorizedOwnerAndWipesSecret() = runTest {
        val owners = HiddenAppOwners()
        owners.bind("agent", DisplayPolicy.PhysicalAllowed)
        val screenUnlock = mockk<ScreenUnlock>()
        coEvery { screenUnlock.unlock(CredentialKind.Pin, any()) } returns Result.Success(UnlockConfirmation.CredentialAccepted)
        val handler = HiddenAppUnlockHandler(owners, screenUnlock)
        val secret = "1234".toCharArray()

        val reply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u1", "agent", CredentialKind.Pin, secret))

        assertEquals(HiddenProtocolReply.Unlocked("u1"), reply)
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun rejectsVirtualOnlyAndInvalidCredentialsWhileWipingSecret() = runTest {
        val owners = HiddenAppOwners()
        owners.bind("virtual", DisplayPolicy.VirtualOnly)
        owners.bind("physical", DisplayPolicy.PhysicalAllowed)
        val screenUnlock = mockk<ScreenUnlock>()
        val handler = HiddenAppUnlockHandler(owners, screenUnlock)

        val virtualSecret = "1234".toCharArray()
        val virtualReply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u1", "virtual", CredentialKind.Pin, virtualSecret))
            as HiddenProtocolReply.Failure
        assertEquals("initialization", virtualReply.stage)
        assertTrue(virtualSecret.all { it == '\u0000' })

        val badPin = "12ab".toCharArray()
        val badPinReply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u2", "physical", CredentialKind.Pin, badPin))
            as HiddenProtocolReply.Failure
        assertEquals("initialization", badPinReply.stage)
        assertTrue(badPin.all { it == '\u0000' })

        val badPassword = "pass\nword".toCharArray()
        val badPassReply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u3", "physical", CredentialKind.Password, badPassword))
            as HiddenProtocolReply.Failure
        assertEquals("initialization", badPassReply.stage)
        assertTrue(badPassword.all { it == '\u0000' })

        coVerify(exactly = 0) { screenUnlock.unlock(any(), any()) }
    }

    @Test
    fun propagatesUnlockPhaseFailure() = runTest {
        val owners = HiddenAppOwners()
        owners.bind("agent", DisplayPolicy.PhysicalAllowed)
        val screenUnlock = mockk<ScreenUnlock>()
        coEvery { screenUnlock.unlock(CredentialKind.Password, any()) } returns Result.Failure(UnlockPhase.Submit)
        val handler = HiddenAppUnlockHandler(owners, screenUnlock)
        val secret = "valid pass!".toCharArray()

        val reply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u4", "agent", CredentialKind.Password, secret))
            as HiddenProtocolReply.Failure

        assertEquals("screen_unlock_failed", reply.error.code)
        assertEquals("submit", reply.stage)
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun handlesNoneCredentialValidation() = runTest {
        val owners = HiddenAppOwners()
        owners.bind("agent", DisplayPolicy.PhysicalAllowed)
        val screenUnlock = mockk<ScreenUnlock>()
        coEvery { screenUnlock.unlock(CredentialKind.None, any()) } returns Result.Success(UnlockConfirmation.Dismissed)
        val handler = HiddenAppUnlockHandler(owners, screenUnlock)

        val validReply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u5", "agent", CredentialKind.None, CharArray(0)))
        assertEquals(HiddenProtocolReply.Unlocked("u5"), validReply)

        val nonEmpty = "1234".toCharArray()
        val invalidReply = handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u6", "agent", CredentialKind.None, nonEmpty))
            as HiddenProtocolReply.Failure
        assertEquals("initialization", invalidReply.stage)
        assertTrue(nonEmpty.all { it == '\u0000' })
    }

    @Test
    fun propagatesCancellationAndWipesSecretOnCancelledCoroutine() = runTest {
        val owners = HiddenAppOwners()
        owners.bind("agent", DisplayPolicy.PhysicalAllowed)
        val screenUnlock = mockk<ScreenUnlock>()
        val handler = HiddenAppUnlockHandler(owners, screenUnlock)
        val secret = "1234".toCharArray()
        var cancelled = false
        val job = launch {
            coEvery { screenUnlock.unlock(CredentialKind.Pin, any()) } coAnswers {
                cancel()
                throw IllegalStateException("cancelled during unlock")
            }
            try {
                handler.unlockScreen(HiddenProtocolRequest.UnlockScreen("u7", "agent", CredentialKind.Pin, secret))
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        job.join()
        assertTrue(cancelled)
        assertTrue(secret.all { it == '\u0000' })
    }
}
