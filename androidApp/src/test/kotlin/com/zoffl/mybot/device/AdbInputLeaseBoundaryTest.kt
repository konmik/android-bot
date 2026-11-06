package com.zoffl.mybot.device

import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import com.zoffl.mybot.gateway.device.AdbInputLease
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class AdbInputLeaseBoundaryTest {
    @Test
    fun acquiringBeforeTheKeyboardStartsIsPendingAndBecomesReadyWithoutReplacingTheLease() {
        val leases = AdbInputLeases()
        val input = AdbInputSession(leases)
        val lease = leases.begin("owner")
        val query = request("owner", lease)
        assertEquals("input_pending", input.apply(query).getString("error"))
        val keyboard = keyboard()
        input.attach(keyboard)
        assertEquals(7L, input.apply(query).getLong("session"))
        input.detach(keyboard)
        assertEquals("input_pending", input.apply(query).getString("error"))
        verify(exactly = 1) { keyboard.applyInput(any()).let { Unit } }
    }

    @Test
    fun expiredAndRevokedQueriesNeverReachTheKeyboard() {
        val leases = AdbInputLeases()
        val input = AdbInputSession(leases)
        val keyboard = keyboard()
        input.attach(keyboard)
        val expired = leases.begin("expired")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertEquals("cancelled", input.apply(request("expired", expired)).getString("error"))
        val revoked = leases.begin("revoked")
        leases.revoke("revoked", revoked.token)
        assertEquals("cancelled", input.apply(request("revoked", revoked)).getString("error"))
        verify(exactly = 0) { keyboard.applyInput(any()).let { Unit } }
    }

    @Test
    fun aRenewedOwnerCannotUseItsOldLeaseOrAnotherOwnersLease() {
        val leases = AdbInputLeases()
        val input = AdbInputSession(leases)
        val keyboard = keyboard()
        input.attach(keyboard)
        val first = leases.begin("first")
        val virtual = leases.begin("virtual")
        val replacement = leases.begin("first")
        assertEquals("cancelled", input.apply(request("first", first)).getString("error"))
        assertEquals("cancelled", input.apply(request("first", virtual)).getString("error"))
        assertFalse(input.apply(request("first", replacement)).containsKey("error"))
        leases.revoke("first", replacement.token)
        assertFalse(input.apply(request("virtual", virtual)).containsKey("error"))
        verify(exactly = 2) { keyboard.applyInput(any()).let { Unit } }
    }

    @Test
    fun revokingTheLeaseAlsoBlocksAQueuedEdit() {
        val leases = AdbInputLeases()
        val input = AdbInputSession(leases)
        val keyboard = keyboard()
        input.attach(keyboard)
        val lease = leases.begin("owner")
        val query = request("owner", lease)
        assertEquals(7L, input.apply(query).getLong("session"))
        leases.revoke("owner", lease.token)
        val edit = Bundle(query).apply { putString("operation", "type"); putString("value", "Never written") }
        assertEquals("cancelled", input.apply(edit).getString("error"))
        verify(exactly = 1) { keyboard.applyInput(any()).let { Unit } }
    }

    @Test
    fun aKeyboardDetachedAfterAcquisitionCannotReceiveTheQueuedEdit() {
        val leases = AdbInputLeases()
        val input = AdbInputSession(leases)
        val keyboard = keyboard()
        input.attach(keyboard)
        val lease = leases.begin("owner")
        val query = request("owner", lease)
        assertEquals(7L, input.apply(query).getLong("session"))
        input.detach(keyboard)
        val edit = Bundle(query).apply { putString("operation", "type"); putLong("session", 7); putString("value", "Never written") }
        assertEquals("stale_input", input.apply(edit).getString("error"))
        assertEquals("input_pending", input.apply(query).getString("error"))
        verify(exactly = 1) { keyboard.applyInput(any()).let { Unit } }
    }

    private fun keyboard() = mockk<AdbInputMethod> {
        every { applyInput(any()) } returns Result.Success(Bundle().apply { putLong("session", 7) })
    }

    private fun request(owner: String, lease: AdbInputLease) = Bundle().apply {
        putString("operation", "session")
        putString("inputOwner", owner)
        putString("inputLease", lease.token)
    }
}
