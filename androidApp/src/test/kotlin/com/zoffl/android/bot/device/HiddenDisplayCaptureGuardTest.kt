package com.zoffl.android.bot.device

import android.content.Context
import android.hardware.display.DisplayManager
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenDisplayTarget
import com.zoffl.android.bot.gateway.device.executeHiddenCapture
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenDisplayCaptureGuardTest {
    private fun missingDisplayContext(): Context {
        val displays = mockk<DisplayManager> {
            every { getDisplay(any()) } returns null
        }
        return mockk {
            every { getSystemService(DisplayManager::class.java) } returns displays
        }
    }

    @Test
    fun reportsTargetGuardFailureWhenVirtualDisplayBecomesUnavailableDuringCapture() = runTest {
        val target = mockk<HiddenDisplayTarget> { every { displayId() } returns 42 }
        val error = executeHiddenCapture(missingDisplayContext(), target) {
            Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }.assertFailure()
        assertEquals("user_takeover", error.code)
    }

    @Test
    fun keepsDisplayUnavailableWhenTargetGuardSucceedsOrTargetIsPhysical() = runTest {
        val target = mockk<HiddenDisplayTarget> { every { displayId() } returns 42 }
        val virtualError = executeHiddenCapture(missingDisplayContext(), target) {
            Result.Success(Unit)
        }.assertFailure()
        assertEquals("display_unavailable", virtualError.code)

        var guarded = false
        val physicalError = executeHiddenCapture(missingDisplayContext(), null) {
            guarded = true
            Result.Failure(DeviceError("user_takeover", "user_takeover"))
        }.assertFailure()
        assertEquals("display_unavailable", physicalError.code)
        assertEquals(false, guarded)
    }
}
