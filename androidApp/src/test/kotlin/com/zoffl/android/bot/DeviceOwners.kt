package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.gateway.device.AdbTakeoverEvent
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.LaunchResult
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

class DeviceTestOwners(
    ioDispatcher: CoroutineDispatcher,
    backend: DeviceAdbBackend = mockk {
        every { forget(any()) } returns Unit
        coEvery { launchIntent(any(), any(), any(), any()) } returns Result.Success(LaunchResult(true))
        coEvery { tap(any(), any(), any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { longPress(any(), any(), any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { swipe(any(), any(), any(), any(), any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { type(any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { editorAction(any(), any(), any()) } returns Result.Success(Unit)
        coEvery { press(any(), any(), any()) } returns Result.Success(Unit)
        coEvery { waitForIdle(any(), any(), any()) } returns Result.Success(Unit)
    },
    val connectionState: MutableStateFlow<AdbConnectionState> = MutableStateFlow(AdbConnectionState.Disconnected()),
) {
    private val statusEventsFlow = MutableSharedFlow<AdbTransportStatus>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val takeoverEventsFlow = MutableSharedFlow<AdbTakeoverEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    private val transport = mockk<AdbTransport> {
        every { statusEvents } returns statusEventsFlow.asSharedFlow()
        every { takeoverEvents } returns takeoverEventsFlow.asSharedFlow()
        every { requireConnected() } returns Result.Success(Unit)
        coEvery { bindOwner(any(), any()) } returns Result.Success(Unit)
        coEvery { clearTarget(any()) } returns Result.Success(Unit)
        coEvery { apps(any(), any()) } returns Result.Success(emptyList())
    }
    private val connection = mockk<AdbConnection> {
        every { state } returns connectionState.asStateFlow()
    }
    private val setup = mockk<AndroidAdbSetup> {
        every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow()
    }
    private val credentials = mockk<ScreenCredentials> {
        coEvery { requireUnlocked(any()) } returns Result.Success(Unit)
    }
    private val dispatchers = mockDispatchers(ioDispatcher)
    val hiddenApps = HiddenApps(transport, dispatchers)
    val deviceControl = AndroidDeviceControl(
        connection,
        setup,
        hiddenApps,
        backend,
        AdbInputSession(connection, AdbInputGateway(dispatchers), mockk<AdbInputRecoveryStore>(), dispatchers),
        credentials,
        DeviceControlLeases(),
        dispatchers,
    )
}

fun testDeviceControl(ioDispatcher: CoroutineDispatcher): AndroidDeviceControl = DeviceTestOwners(ioDispatcher).deviceControl
