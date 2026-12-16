package com.zoffl.mybot.device

import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import android.os.SystemClock
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.ControlStep
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.device.ScreenshotResult
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbInputCommand
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputReply
import com.zoffl.mybot.stateful.device.AdbInputSession
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlLeases
import com.zoffl.mybot.stateful.device.isInputLeasesIdle
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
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
        val leases = AdbInputLeases(connection, mockDispatchers(dispatcher))
        val input = AdbInputSession(leases, mockDispatchers(dispatcher))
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
            apps, backend, leases, credentials, DeviceControlLeases(mockDispatchers(dispatcher)), mockDispatchers(dispatcher),
        )
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        control.executeStep(owner, ControlStep.Screenshot, ActionDisplay.Physical, 1000).assertSuccess()
        val lease = leases.begin(owner)

        control.finish(owner)

        assertEquals("cancelled", (input.execute(owner, lease.token, sessionCommand()) as AdbInputReply.Failed).error)
    }

    @Test
    fun expiredLeasesDoNotBlockRecoveryButLiveLeasesDo() = runTest {
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        val expired = leases.begin("expired")
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        val live = leases.begin("live")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertFalse(isInputLeasesIdle(leases.state.value))
        ShadowSystemClock.advanceBy(Duration.ofMillis(live.expiresAt - SystemClock.uptimeMillis()))

        assertTrue(isInputLeasesIdle(leases.state.value))
    }

    @Test
    fun acquiringBeforeTheKeyboardStartsIsPendingAndBecomesReadyWithoutReplacingTheLease() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val input = AdbInputSession(leases, mockDispatchers(dispatcher))
        val lease = leases.begin("owner")
        assertEquals("input_pending", (input.execute("owner", lease.token, sessionCommand()) as AdbInputReply.Failed).error)
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        assertEquals(7L, (input.execute("owner", lease.token, sessionCommand()) as AdbInputReply.Session).session)
        input.setAttached(false)
        assertEquals("input_pending", (input.execute("owner", lease.token, sessionCommand()) as AdbInputReply.Failed).error)
        assertEquals(1, applied)
    }

    @Test
    fun expiredAndRevokedQueriesNeverReachTheKeyboard() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val input = AdbInputSession(leases, mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val expired = leases.begin("expired")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertEquals("cancelled", (input.execute("expired", expired.token, sessionCommand()) as AdbInputReply.Failed).error)
        val revoked = leases.begin("revoked")
        leases.revoke("revoked", revoked.token)
        assertEquals("cancelled", (input.execute("revoked", revoked.token, sessionCommand()) as AdbInputReply.Failed).error)
        assertEquals(0, applied)
    }

    @Test
    fun aRenewedOwnerCannotUseItsOldLeaseOrAnotherOwnersLease() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val input = AdbInputSession(leases, mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val first = leases.begin("first")
        val virtual = leases.begin("virtual")
        val replacement = leases.begin("first")
        assertEquals("cancelled", (input.execute("first", first.token, sessionCommand()) as AdbInputReply.Failed).error)
        assertEquals("cancelled", (input.execute("first", virtual.token, sessionCommand()) as AdbInputReply.Failed).error)
        assertTrue(input.execute("first", replacement.token, sessionCommand()) is AdbInputReply.Session)
        leases.revoke("first", replacement.token)
        assertTrue(input.execute("virtual", virtual.token, sessionCommand()) is AdbInputReply.Session)
        assertEquals(2, applied)
    }

    @Test
    fun revokingTheLeaseAlsoBlocksAQueuedEdit() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val input = AdbInputSession(leases, mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val lease = leases.begin("owner")
        assertEquals(7L, (input.execute("owner", lease.token, sessionCommand()) as AdbInputReply.Session).session)
        leases.revoke("owner", lease.token)
        val edit = AdbInputCommand.Type("editor.app", 0, 7L, "Never written")
        assertEquals("cancelled", (input.execute("owner", lease.token, edit) as AdbInputReply.Failed).error)
        assertEquals(1, applied)
    }

    @Test
    fun aKeyboardDetachedAfterAcquisitionCannotReceiveTheQueuedEdit() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val input = AdbInputSession(leases, mockDispatchers(dispatcher))
        var applied = 0
        attachKeyboard(backgroundScope, dispatcher, input) { applied++ }
        val lease = leases.begin("owner")
        assertEquals(7L, (input.execute("owner", lease.token, sessionCommand()) as AdbInputReply.Session).session)
        input.setAttached(false)
        val edit = AdbInputCommand.Type("editor.app", 0, 7L, "Never written")
        assertEquals("stale_input", (input.execute("owner", lease.token, edit) as AdbInputReply.Failed).error)
        assertEquals("input_pending", (input.execute("owner", lease.token, sessionCommand()) as AdbInputReply.Failed).error)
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
                val req = state.activeRequest ?: return@collect
                if (req.id != handled) {
                    handled = req.id
                    onApply()
                    input.completeRequest(req.id, AdbInputReply.Session(7L, state.generation))
                }
            }
        }
    }

    private fun sessionCommand() = AdbInputCommand.Session("editor.app", 0, -1L)
}
