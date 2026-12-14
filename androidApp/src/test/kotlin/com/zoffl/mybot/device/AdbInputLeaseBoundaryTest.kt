package com.zoffl.mybot.device

import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.DeviceAction
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceCommand
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbInputEditor
import com.zoffl.mybot.stateful.device.AdbInputLease
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class AdbInputLeaseBoundaryTest {
    @Test
    fun finishingControlRejectsQueuedInputBeforeCleanupRuns() = runTest {
        val leases = AdbInputLeases()
        val input = AdbInputSession(leases)
        input.attach(keyboard())
        val transport = MutableStateFlow(AdbConnectionState(connected = true))
        val connection = mockk<AdbConnection> { every { state } returns transport.asStateFlow() }
        val apps = mockk<HiddenApps> {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Unit
        }
        val backend = spyk(DeviceAdbBackend(mockk(), ScreenshotFrames(), apps, leases))
        coEvery { backend.execute(any(), any(), any(), any(), any()) } returns Result.Success(buildJsonObject {})
        val credentials = mockk<ScreenCredentials> { coEvery { requireReady() } returns Result.Success(Unit) }
        val screen = mockk<ScreenStatus> { every { unlocked() } returns true }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val control = AndroidDeviceControl(connection, AndroidAdbSetup(connection, mockk(relaxed = true), mockk(relaxed = true), dispatcher), apps, backend, credentials, screen, dispatcher)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        control.execute(owner, DeviceCommand(DeviceAction.Screenshot, buildJsonObject {}, 1000)).assertSuccess()
        val lease = leases.begin(owner)

        val cleanup = control.finish(owner)

        assertFalse(cleanup.isCompleted)
        assertEquals("cancelled", input.apply(request(owner, lease)).getString("error"))
        cleanup.join()
    }

    @Test
    fun expiredLeasesDoNotBlockRecoveryButLiveLeasesDo() {
        val leases = AdbInputLeases()
        val expired = leases.begin("expired")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val live = leases.begin("live")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertFalse(leases.isIdle())
        ShadowSystemClock.advanceBy(Duration.ofMillis(live.expiresAt - SystemClock.uptimeMillis()))

        assertTrue(leases.isIdle())
    }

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
        verify(exactly = 1) { keyboard.applyInput(any()) }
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
        verify(exactly = 0) { keyboard.applyInput(any()) }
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
        verify(exactly = 2) { keyboard.applyInput(any()) }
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
        verify(exactly = 1) { keyboard.applyInput(any()) }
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
        verify(exactly = 1) { keyboard.applyInput(any()) }
    }

    private fun keyboard() = mockk<AdbInputEditor> {
        every { applyInput(any()) } returns Result.Success(Bundle().apply { putLong("session", 7) })
    }

    private fun request(owner: String, lease: AdbInputLease) = Bundle().apply {
        putString("operation", "session")
        putString("inputOwner", owner)
        putString("inputLease", lease.token)
    }
}
