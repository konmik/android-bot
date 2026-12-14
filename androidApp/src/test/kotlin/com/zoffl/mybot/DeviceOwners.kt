package com.zoffl.mybot

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.AdbTransportSnapshot
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.buildJsonObject

class DeviceTestOwners(
    ioDispatcher: CoroutineDispatcher,
    backend: DeviceAdbBackend = mockk {
        every { forget(any()) } returns Unit
        coEvery { execute(any(), any(), any(), any(), any()) } returns Result.Success(buildJsonObject {})
    },
    val connectionState: MutableStateFlow<AdbConnectionState> = MutableStateFlow(AdbConnectionState()),
) {
    private val transport = mockk<AdbTransport> {
        every { snapshot() } answers {
            val current = connectionState.value
            AdbTransportSnapshot(
                connected = current.connected,
                generation = current.generation,
                connecting = current.connecting,
                authorization = current.authorization,
            )
        }
        every { forgetTarget(any()) } returns Unit
        coEvery { rpc(any(), any(), any()) } returns Result.Success(buildJsonObject {})
    }
    private val connection = mockk<AdbConnection> {
        every { state } returns connectionState.asStateFlow()
    }
    private val credentials = mockk<ScreenCredentials> {
        coEvery { requireReady() } returns Result.Success(Unit)
    }
    private val screen = mockk<ScreenStatus> {
        every { unlocked() } returns true
    }
    val hiddenApps = HiddenApps(transport)
    val deviceControl = AndroidDeviceControl(connection, AndroidAdbSetup(connection, mockk(relaxed = true), mockk(relaxed = true), ioDispatcher), hiddenApps, backend, credentials, screen, ioDispatcher)
}

fun testDeviceControl(ioDispatcher: CoroutineDispatcher): AndroidDeviceControl = DeviceTestOwners(ioDispatcher).deviceControl
