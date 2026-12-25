package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.os.SystemClock
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.ScreenshotFrames
import com.zoffl.android.bot.gateway.device.ScreenshotResult
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputReply
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.activeOperationId
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.device.isInputLeasesIdle
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Duration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class AdbInputLeaseBoundaryTest {
    @Test
    fun finishingControlRejectsQueuedInput() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val transport = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val connection = mockk<AdbConnection> { every { state } returns transport.asStateFlow() }
        val input = AdbInputSession(connection, mockDispatchers(dispatcher))
        attachKeyboard(backgroundScope, dispatcher, input)
        val apps = mockk<HiddenApps> {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Unit
        }
        val backend = spyk(DeviceAdbBackend(mockk(), ScreenshotFrames(), apps, mockDispatchers(dispatcher)))
        coEvery { backend.screenshot(any(), any()) } returns Result.Success(ScreenshotResult("s1", 0, 0, "/p.png", 10, 10, 10, 10, 1.0, 1.0))
        val credentials = mockk<ScreenCredentials> { coEvery { requireUnlocked(any()) } returns Result.Success(Unit) }
        val control = AndroidDeviceControl(
            connection,
            AndroidAdbSetup(connection, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockDispatchers(dispatcher)),
            apps, backend, input, credentials, DeviceControlLeases(mockDispatchers(dispatcher)), mockDispatchers(dispatcher),
        )
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        control.executeStep(owner, ControlStep.Screenshot, ActionDisplay.Physical, 1000).assertSuccess()
        val lease = input.beginLease(owner)

        control.finish(owner)

        assertEquals("cancelled", (input.acquireSession(owner, lease.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
    }

    @Test
    fun expiredLeasesDoNotBlockRecoveryButLiveLeasesDo() = runTest {
        val input = AdbInputSession(mockAdbConnection(), mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        val expired = input.beginLease("expired")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val live = input.beginLease("live")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertFalse(isInputLeasesIdle(input.state.value.leases))
        ShadowSystemClock.advanceBy(Duration.ofMillis(live.expiresAt - SystemClock.uptimeMillis()))

        assertTrue(isInputLeasesIdle(input.state.value.leases))
    }

    @Test
    fun acquiringBeforeTheKeyboardStartsIsPendingAndBecomesReadyWithoutReplacingTheLease() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        val lease = input.beginLease("owner")
        assertEquals("input_pending", (input.acquireSession("owner", lease.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        assertEquals(7L, (input.acquireSession("owner", lease.token, "editor.app", 0, -1L) as AdbInputReply.Session).session)
        input.setAttached(false)
        assertEquals("input_pending", (input.acquireSession("owner", lease.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        assertEquals(1, applied)
    }

    @Test
    fun expiredAndRevokedQueriesNeverReachTheKeyboard() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val expired = input.beginLease("expired")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertEquals("cancelled", (input.acquireSession("expired", expired.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        val revoked = input.beginLease("revoked")
        input.revokeLease("revoked", revoked.token)
        assertEquals("cancelled", (input.acquireSession("revoked", revoked.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        assertEquals(0, applied)
    }

    @Test
    fun aRenewedOwnerCannotUseItsOldLeaseOrAnotherOwnersLease() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val first = input.beginLease("first")
        val virtual = input.beginLease("virtual")
        val replacement = input.beginLease("first")
        assertEquals("cancelled", (input.acquireSession("first", first.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        assertEquals("cancelled", (input.acquireSession("first", virtual.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        assertTrue(input.acquireSession("first", replacement.token, "editor.app", 0, -1L) is AdbInputReply.Session)
        input.revokeLease("first", replacement.token)
        assertTrue(input.acquireSession("virtual", virtual.token, "editor.app", 0, -1L) is AdbInputReply.Session)
        assertEquals(2, applied)
    }

    @Test
    fun revokingTheLeaseAlsoBlocksAQueuedEdit() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val lease = input.beginLease("owner")
        assertEquals(7L, (input.acquireSession("owner", lease.token, "editor.app", 0, -1L) as AdbInputReply.Session).session)
        input.revokeLease("owner", lease.token)
        assertEquals("cancelled", (input.typeText("owner", lease.token, "editor.app", 0, 7L, "Never written") as AdbInputReply.Failed).error)
        assertEquals(1, applied)
    }

    @Test
    fun aKeyboardDetachedAfterAcquisitionCannotReceiveTheQueuedEdit() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(mockAdbConnection(), mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val lease = input.beginLease("owner")
        assertEquals(7L, (input.acquireSession("owner", lease.token, "editor.app", 0, -1L) as AdbInputReply.Session).session)
        input.setAttached(false)
        assertEquals("stale_input", (input.typeText("owner", lease.token, "editor.app", 0, 7L, "Never written") as AdbInputReply.Failed).error)
        assertEquals("input_pending", (input.acquireSession("owner", lease.token, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        assertEquals(1, applied)
    }

    private fun attachKeyboard(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        input: AdbInputSession,
        onApply: () -> Unit = {},
    ) {
        input.setAttached(true)
        var handled = 0L
        scope.launch(dispatcher) {
            input.state.collect { state ->
                val operation = state.activeOperation ?: return@collect
                val id = activeOperationId(operation)
                if (id != handled) {
                    handled = id
                    onApply()
                    input.completeOperation(id, AdbInputReply.Session(7L, state.generation))
                }
            }
        }
    }
}
