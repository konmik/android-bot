package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AndroidKeyguard
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.ScreenUnlock
import com.zoffl.android.bot.gateway.device.UnlockConfirmation
import com.zoffl.android.bot.gateway.device.UnlockPhase
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenUnlockTest {
    @Test
    fun confirmsFinalUnlockInsideKeyguardSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val keyguard = mockk<AndroidKeyguard>()
        coEvery { keyguard.close() } returns Unit
        coEvery { keyguard.isUserForeground() } returns Result.Success(true)
        coEvery { keyguard.isUnlocked() } returns Result.Success(true)

        val unlock = ScreenUnlock(keyguard, mockDispatchers(dispatcher))
        val outcome = unlock.unlock(CredentialKind.None, CharArray(0)).assertSuccess()

        assertEquals(UnlockConfirmation.AlreadyUnlocked, outcome)
        coVerifyOrder {
            keyguard.isUserForeground()
            keyguard.isUnlocked()
            keyguard.isUnlocked()
            keyguard.close()
        }
    }

    @Test
    fun unlocksPinWithManualSubmitAndHandlesKeyguardFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val keyguard = mockk<AndroidKeyguard>()
        coEvery { keyguard.close() } returns Unit
        coEvery { keyguard.isUserForeground() } returns Result.Success(true)
        coEvery { keyguard.isUnlocked() } returnsMany listOf(
            Result.Success(false),
            Result.Success(false),
            Result.Success(true),
            Result.Success(true),
        )
        coEvery { keyguard.isAwake() } returns Result.Success(true)
        coEvery { keyguard.dismiss() } returns Result.Success(true)
        coEvery { keyguard.isDeviceSecure() } returns Result.Success(true)
        coEvery { keyguard.connect() } returns Result.Success(true)
        coEvery { keyguard.hasControls(CredentialKind.Pin) } returns Result.Success(true)
        coEvery { keyguard.hasPinSubmit() } returns Result.Success(true)
        coEvery { keyguard.pressDigit(any()) } returns Result.Success(true)
        coEvery { keyguard.submit(CredentialKind.Pin) } returns Result.Success(true)

        val unlock = ScreenUnlock(keyguard, mockDispatchers(dispatcher))
        val result = unlock.unlock(CredentialKind.Pin, "1234".toCharArray()).assertSuccess()
        assertEquals(UnlockConfirmation.CredentialAccepted, result)

        coEvery { keyguard.isUserForeground() } returns Result.Failure(DeviceError("screen_unlock_failed", "boom"))
        val failure = unlock.unlock(CredentialKind.Pin, "1234".toCharArray()).assertFailure()
        assertEquals(UnlockPhase.Initialization, failure)
    }

    @Test
    fun dismissesInsecureAndNoneCredentialsAndHandlesDismissFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val keyguard = mockk<AndroidKeyguard>()
        coEvery { keyguard.close() } returns Unit
        coEvery { keyguard.isUserForeground() } returns Result.Success(true)
        coEvery { keyguard.isAwake() } returns Result.Success(true)
        coEvery { keyguard.dismiss() } returns Result.Success(true)
        coEvery { keyguard.isUnlocked() } returnsMany listOf(
            Result.Success(false),
            Result.Success(false),
            Result.Success(true),
            Result.Success(true),
        )

        val unlock = ScreenUnlock(keyguard, mockDispatchers(dispatcher))
        val noneOutcome = unlock.unlock(CredentialKind.None, CharArray(0)).assertSuccess()
        assertEquals(UnlockConfirmation.Dismissed, noneOutcome)

        coEvery { keyguard.isUnlocked() } returnsMany listOf(
            Result.Success(false),
            Result.Success(false),
            Result.Success(true),
            Result.Success(true),
        )
        coEvery { keyguard.isDeviceSecure() } returns Result.Success(false)
        val insecureOutcome = unlock.unlock(CredentialKind.Pin, "1234".toCharArray()).assertSuccess()
        assertEquals(UnlockConfirmation.Dismissed, insecureOutcome)

        coEvery { keyguard.isUnlocked() } returnsMany listOf(Result.Success(false), Result.Success(false))
        coEvery { keyguard.isDeviceSecure() } returns Result.Failure(DeviceError("screen_unlock_failed", "fail"))
        assertEquals(UnlockPhase.Dismiss, unlock.unlock(CredentialKind.Pin, "1234".toCharArray()).assertFailure())

        coEvery { keyguard.isUnlocked() } returnsMany listOf(Result.Success(false), Result.Success(false))
        coEvery { keyguard.dismiss() } returns Result.Success(false)
        assertEquals(UnlockPhase.Dismiss, unlock.unlock(CredentialKind.None, CharArray(0)).assertFailure())
    }
}
