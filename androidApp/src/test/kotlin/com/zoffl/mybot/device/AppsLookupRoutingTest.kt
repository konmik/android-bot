package com.zoffl.mybot.device

import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.AdbTransportSnapshot
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceOwnerContext
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.util.Result
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class AppsLookupRoutingTest {
    @Test
    fun virtualOwnerCanLookUpAppsBeforeLaunchingWithoutClaimingControl() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val connectionState = MutableStateFlow(AdbTransportSnapshot(connected = true))
        val connection = mockk<AdbTransport> {
            every { snapshot() } answers { connectionState.value }
            every { requireConnected() } returns Result.Success(Unit)
        }
        val query = buildJsonObject { put("query", "Waterfox") }
        val result = buildJsonObject { put("apps", JsonArray(emptyList())) }
        coEvery { connection.rpc(owner, "bind-owner", any()) } returns Result.Success(buildJsonObject {})
        coEvery { connection.rpc(owner, "apps", query) } returns Result.Success(result)
        val apps = HiddenApps(connection, policies)

        assertEquals(result, apps.lookup(owner, query).assertSuccess())
        assertEquals("hidden_target_required", apps.resolveDisplay(owner).assertFailure().code)
        assertEquals(AdbTransportSnapshot(connected = true), connectionState.value)
        coVerify(exactly = 1) { connection.rpc(owner, "apps", query) }
        coVerify(exactly = 2) { connection.rpc(any(), any(), any()) }
    }

    @Test
    fun invalidLookupArgumentsAreRejectedBeforeConnectionOrRpc() = runTest {
        val connection = mockk<AdbTransport>()
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.VirtualOnly)
        val apps = HiddenApps(connection, policies)
        for (value in listOf(JsonPrimitive(3), JsonNull, buildJsonObject {})) {
            assertEquals("invalid_arguments", apps.lookup(owner, buildJsonObject { put("query", value) }).assertFailure().code)
        }
        assertEquals("invalid_arguments", apps.lookup(owner, buildJsonObject { put("hidden", true) }).assertFailure().code)
        verify { connection wasNot Called }
    }

    @Test
    fun routerAuthenticatesLookupAndLeavesDeviceControlUntouched() = runTest {
        val device = mockk<AndroidDeviceControl>()
        val apps = mockk<HiddenApps>()
        val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), device, apps)
        val query = buildJsonObject { put("query", "Waterfox") }
        val result = buildJsonObject {}
        every { device.ownerContext("owner") } returns Result.Success(DeviceOwnerContext(DisplayPolicy.VirtualOnly))
        coEvery { apps.lookup("owner", query) } returns Result.Success(result)

        assertEquals(result, router.execute(DeviceRequest("lookup", "owner", "apps", query)).assertSuccess())
        coVerify(exactly = 1) { apps.lookup("owner", query) }
        coVerify(exactly = 0) { device.execute(any()) }
        val error = DeviceError("invalid_owner", "Conversation closed")
        every { device.ownerContext("owner") } returns Result.Failure(error)
        assertEquals(error, router.execute(DeviceRequest("lookup", "owner", "apps", query)).assertFailure())
        coVerify(exactly = 1) { apps.lookup(any(), any()) }
    }
}
