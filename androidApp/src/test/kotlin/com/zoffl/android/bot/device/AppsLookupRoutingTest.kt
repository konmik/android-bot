package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.InstalledApp
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceOwnerContext
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class AppsLookupRoutingTest {
    @Test
    fun virtualOwnerCanLookUpAppsBeforeLaunchingWithoutClaimingControl() = runTest {
        val owner = "owner"
        val status = MutableStateFlow<AdbTransportStatus>(AdbTransportStatus.Connected())
        val connection = mockk<AdbTransport> {
            every { statusEvents } returns status
            every { takeoverEvents } returns emptyFlow()
            every { requireConnected() } returns Result.Success(Unit)
        }
        val result = emptyList<InstalledApp>()
        coEvery { connection.bindOwner(owner, DisplayPolicy.VirtualOnly) } returns Result.Success(Unit)
        coEvery { connection.apps(owner, "Waterfox") } returns Result.Success(result)
        val apps = HiddenApps(connection, mockDispatchers(StandardTestDispatcher(testScheduler)))

        assertEquals(result, apps.lookup(owner, DisplayPolicy.VirtualOnly, "Waterfox").assertSuccess())
        assertEquals("hidden_target_required", apps.resolveDisplay(owner, DisplayPolicy.VirtualOnly).assertFailure().code)
        assertEquals(AdbTransportStatus.Connected(), status.value)
        coVerify(exactly = 1) { connection.bindOwner(owner, DisplayPolicy.VirtualOnly) }
        coVerify(exactly = 1) { connection.apps(owner, "Waterfox") }
    }

    @Test
    fun invalidLookupArgumentsAreRejectedBeforeConnectionOrRpc() {
        for (value in listOf(JsonPrimitive(3), JsonNull, buildJsonObject {})) {
            val raw = buildJsonObject {
                put("id", "lookup"); put("owner", "owner"); put("command", "apps")
                put("args", buildJsonObject { put("query", value) })
            }.toString()
            assertEquals("invalid_arguments", decodeDeviceRequest(raw).assertFailure().error.code)
        }
        val badLimit = buildJsonObject {
            put("id", "lookup"); put("owner", "owner"); put("command", "apps")
            put("args", buildJsonObject { put("limit", 0) })
        }.toString()
        assertEquals("invalid_arguments", decodeDeviceRequest(badLimit).assertFailure().error.code)
    }

    @Test
    fun routerAuthenticatesLookupAndLeavesDeviceControlUntouched() = runTest {
        val device = mockk<AndroidDeviceControl>()
        val apps = mockk<HiddenApps>()
        val socketGateway = mockk<DeviceSocketGateway> { every { events } returns emptyFlow() }
        val router = DeviceCommandHandler(mockk(), mockk(), mockk(), mockk(), device, apps, mockAppAnalytics(), socketGateway, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val request = IncomingDeviceRequest("lookup", "owner", 10_000, IncomingDeviceOperation.Apps("Waterfox", null))
        val result = emptyList<InstalledApp>()
        every { device.ownerContext("owner") } returns Result.Success(DeviceOwnerContext(DisplayPolicy.VirtualOnly))
        coEvery { apps.lookup("owner", DisplayPolicy.VirtualOnly, "Waterfox") } returns Result.Success(result)

        assertEquals(DeviceResult.Apps(result), router.execute(request).assertSuccess())
        coVerify(exactly = 1) { apps.lookup("owner", DisplayPolicy.VirtualOnly, "Waterfox") }
        coVerify(exactly = 0) { device.executeStep(any(), any(), any(), any()); device.executeBatch(any(), any(), any()) }
        val error = DeviceError("invalid_owner", "Conversation closed")
        every { device.ownerContext("owner") } returns Result.Failure(error)
        assertEquals(error, router.execute(request).assertFailure())
        coVerify(exactly = 1) { apps.lookup(any(), any(), any()) }
    }
}
