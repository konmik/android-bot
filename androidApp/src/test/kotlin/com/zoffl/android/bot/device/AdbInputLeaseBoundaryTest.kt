package com.zoffl.android.bot.device

import android.app.Application
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import com.zoffl.android.bot.AdbInputProvider
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.gateway.device.AdbInputReply
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.ScreenshotFrames
import com.zoffl.android.bot.gateway.device.ScreenshotResult
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.device.isInputLeaseValid
import com.zoffl.android.bot.stateful.device.isInputLeasesIdle
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowSystemClock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class AdbInputLeaseBoundaryTest {
    @Before
    fun useShellUid() {
        ShadowBinder.setCallingUid(2000)
    }

    @Test
    fun finishingControlRejectsQueuedInput() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val transport = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val connection = mockk<AdbConnection> { every { state } returns transport.asStateFlow() }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow() }
        val gateway = AdbInputGateway(dispatchers)
        val recoveryStore = AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers)
        val input = AdbInputSession(connection, gateway, recoveryStore, dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        attachKeyboard(gateway)
        val apps = mockk<HiddenApps> {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Result.Success(Unit)
        }
        val backend = spyk(DeviceAdbBackend(mockk(), ScreenshotFrames(), apps, dispatchers))
        coEvery { backend.screenshot(any(), any()) } returns Result.Success(ScreenshotResult("s1", 0, 0, "/p.png", 10, 10, 10, 10, 1.0, 1.0))
        val credentials = mockk<ScreenCredentials> { coEvery { requireUnlocked(any()) } returns Result.Success(Unit) }
        val control = AndroidDeviceControl(
            connection,
            setup,
            apps,
            backend,
            input,
            credentials,
            DeviceControlLeases(),
            dispatchers,
        )
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        control.executeStep(owner, ControlStep.Screenshot, ActionDisplay.Physical, 1000).assertSuccess()
        val lease = input.beginLease(owner)

        control.finish(owner)

        assertEquals("cancelled", callSession(provider, owner, lease.token).getString("error"))
    }

    @Test
    fun expiredLeasesDoNotBlockRecoveryButLiveLeasesDo() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val input = AdbInputSession(mockAdbConnection(), AdbInputGateway(dispatchers), mockk(), dispatchers)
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
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)
        val input = AdbInputSession(mockAdbConnection(), gateway, AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers), dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        val lease = input.beginLease("owner")
        assertEquals("input_pending", callSession(provider, "owner", lease.token).getString("error"))
        var applied = 0
        val ime = attachKeyboard(gateway) { applied++ }
        assertEquals(1L, callSession(provider, "owner", lease.token).getLong("session", -1L))
        gateway.onServiceDestroyed(ime)
        assertEquals("input_pending", callSession(provider, "owner", lease.token).getString("error"))
        assertEquals(1, applied)
    }

    @Test
    fun expiredAndRevokedQueriesNeverReachTheKeyboard() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)
        val input = AdbInputSession(mockAdbConnection(), gateway, AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers), dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        var applied = 0
        attachKeyboard(gateway) { applied++ }
        val expired = input.beginLease("expired")
        ShadowSystemClock.advanceBy(Duration.ofMillis(expired.expiresAt - SystemClock.uptimeMillis()))
        assertEquals("cancelled", callSession(provider, "expired", expired.token).getString("error"))
        val revoked = input.beginLease("revoked")
        input.revokeLease("revoked", revoked.token)
        assertEquals("cancelled", callSession(provider, "revoked", revoked.token).getString("error"))
        assertEquals(0, applied)
    }

    @Test
    fun aRenewedOwnerCannotUseItsOldLeaseOrAnotherOwnersLease() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)
        val input = AdbInputSession(mockAdbConnection(), gateway, AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers), dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        var applied = 0
        attachKeyboard(gateway) { applied++ }
        val first = input.beginLease("first")
        val virtual = input.beginLease("virtual")
        val replacement = input.beginLease("first")
        assertEquals("cancelled", callSession(provider, "first", first.token).getString("error"))
        assertEquals("cancelled", callSession(provider, "first", virtual.token).getString("error"))
        assertFalse(callSession(provider, "first", replacement.token).containsKey("error"))
        input.revokeLease("first", replacement.token)
        assertFalse(callSession(provider, "virtual", virtual.token).containsKey("error"))
        assertEquals(2, applied)
    }

    @Test
    fun revokingTheLeaseAlsoBlocksAQueuedEdit() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)
        val input = AdbInputSession(mockAdbConnection(), gateway, AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers), dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        var applied = 0
        attachKeyboard(gateway) { applied++ }
        val lease = input.beginLease("owner")
        assertEquals(1L, callSession(provider, "owner", lease.token).getLong("session", -1L))
        input.revokeLease("owner", lease.token)
        assertEquals("cancelled", callType(provider, "owner", lease.token, 1L, "Never written").getString("error"))
        assertEquals(1, applied)
    }

    @Test
    fun aKeyboardDetachedAfterAcquisitionCannotReceiveTheQueuedEdit() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)
        val input = AdbInputSession(mockAdbConnection(), gateway, AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers), dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        var applied = 0
        val ime = attachKeyboard(gateway) { applied++ }
        val lease = input.beginLease("owner")
        assertEquals(1L, callSession(provider, "owner", lease.token).getLong("session", -1L))
        gateway.onServiceDestroyed(ime)
        assertEquals("stale_input", callType(provider, "owner", lease.token, 1L, "Never written").getString("error"))
        assertEquals("input_pending", callSession(provider, "owner", lease.token).getString("error"))
        assertEquals(1, applied)
    }

    @Test
    fun conflatedReconnectGenerationChangeClearsExistingLeases() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val transport = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 1))
        val gateway = AdbInputGateway(dispatchers)
        val input = AdbInputSession(mockAdbConnection(transport), gateway, AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers), dispatchers)
        val provider = AdbInputProvider(input, dispatchers)
        attachKeyboard(gateway)
        val lease = input.beginLease("owner")

        transport.value = AdbConnectionState.Connected(generation = 2)

        assertEquals("cancelled", callSession(provider, "owner", lease.token).getString("error"))
        assertFalse(isInputLeaseValid(input.state.value.leases, "owner", lease.token))
    }

    @Test
    fun detachedGatewayReturnsOperationSpecificDetachedErrorWithoutHanging() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)

        assertEquals("input_pending", (gateway.acquireSession(0L, "editor.app", 0, -1L) as AdbInputReply.Failed).error)
        assertEquals("stale_input", (gateway.typeText(0L, "editor.app", 0, 7L, "hello") as AdbInputReply.Failed).error)
        assertEquals("stale_input", (gateway.performEditorAction(0L, "editor.app", 0, 7L) as AdbInputReply.Failed).error)
    }

    @Test
    fun unexpectedImeExceptionIsCapturedAsActionFailed() = runTest {
        val dispatchers = mockDispatchers(UnconfinedTestDispatcher(testScheduler))
        val gateway = AdbInputGateway(dispatchers)
        val ime = mockk<InputMethodService> {
            every { currentInputEditorInfo } throws IllegalStateException("IME failure")
        }
        gateway.onServiceCreated(ime)

        assertEquals(AdbInputReply.Failed("action_failed", 4L), gateway.acquireSession(4L, "editor.app", 0, -1L))
        assertEquals(AdbInputReply.Failed("action_failed", 4L), gateway.typeText(4L, "editor.app", 0, 4L, "hello"))
        assertEquals(AdbInputReply.Failed("action_failed", 4L), gateway.performEditorAction(4L, "editor.app", 0, 4L))
    }

    private fun attachKeyboard(
        gateway: AdbInputGateway,
        onApply: () -> Unit = {},
    ): InputMethodService {
        val display = mockk<Display> { every { displayId } returns 0 }
        val info = EditorInfo().apply {
            packageName = "editor.app"
            inputType = 1
        }
        val connection = mockk<InputConnection> {
            every { getExtractedText(any(), any()) } returns ExtractedText().apply {
                text = "old"
                startOffset = 0
                partialStartOffset = -1
            }
            every { replaceText(any(), any(), any(), any(), any()) } returns true
        }
        val ime = mockk<InputMethodService>(relaxUnitFun = true) {
            every { this@mockk.display } returns display
            every { currentInputStarted } returns true
            every { currentInputEditorInfo } answers {
                onApply()
                info
            }
            every { currentInputConnection } returns connection
        }
        gateway.onServiceCreated(ime)
        gateway.onInputStarted()
        return ime
    }

    private fun callSession(provider: AdbInputProvider, owner: String, token: String): Bundle =
        provider.call(
            "input",
            null,
            Bundle().apply {
                putString("operation", "session")
                putString("inputOwner", owner)
                putString("inputLease", token)
                putString("package", "editor.app")
                putInt("displayId", 0)
                putLong("afterSession", -1L)
            },
        )

    private fun callType(provider: AdbInputProvider, owner: String, token: String, session: Long, value: String): Bundle =
        provider.call(
            "input",
            null,
            Bundle().apply {
                putString("operation", "type")
                putString("inputOwner", owner)
                putString("inputLease", token)
                putString("package", "editor.app")
                putInt("displayId", 0)
                putLong("session", session)
                putString("value", value)
            },
        )
}
