package com.zoffl.mybot.device

import android.app.Application
import android.hardware.display.DisplayManager
import java.time.Duration
import android.view.Display
import com.zoffl.mybot.result.assertFailure
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import com.zoffl.mybot.gateway.device.ScreenUnlock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ScreenUnlockValidationTest {
    @Test
    fun rejectsInvalidCredentialsBeforeWakingThePhoneAndErasesThem() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(DisplayManager::class.java).getDisplay(0)).setState(Display.STATE_OFF)
        for ((kind, value) in listOf(
            "None" to "1234", "Pattern" to "1234", "Pin" to "123", "Pin" to "1".repeat(65),
            "Pin" to "12x4", "Password" to "123\n", "Password" to "123\u0000"
        )) {
            val secret = value.toCharArray()
            val unlocker = ScreenUnlock(context, AtomicBoolean())
            assertEquals("screen_unlock_failed", unlocker.unlock(kind, secret).assertFailure().code)
            assertEquals("validation", unlocker.stage())
            assertArrayEquals(CharArray(secret.size), secret)
            assertEquals(Display.STATE_OFF, context.getSystemService(DisplayManager::class.java).getDisplay(0).state)
        }
    }

    @Test
    fun cancellationBeforeUnlockErasesCredentials() {
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(RuntimeEnvironment.getApplication(), AtomicBoolean(true))
        assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
        assertEquals("validation", unlocker.stage())
        assertArrayEquals(CharArray(4), secret)
    }

    @Test
    fun anExpiredAttemptErasesCredentialsWithoutWakingThePhone() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(DisplayManager::class.java).getDisplay(0)).setState(Display.STATE_OFF)
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(context, AtomicBoolean())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(8))
        assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
        assertEquals("validation", unlocker.stage())
        assertArrayEquals(CharArray(4), secret)
    }

    @Test
    fun anInterruptedAttemptPreservesTheInterruptAndErasesCredentials() {
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(RuntimeEnvironment.getApplication(), AtomicBoolean())
        Thread.currentThread().interrupt()
        try {
            assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
            assertEquals("validation", unlocker.stage())
            assertArrayEquals(CharArray(4), secret)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
}

