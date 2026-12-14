package com.zoffl.mybot.device

import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.stateful.device.AdbConnectionState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceAction
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.service.device.DeviceCommandRouter

class DisplayPolicyTest {
    private val dispatcher = StandardTestDispatcher()
    private val owners = DeviceTestOwners(dispatcher)
    private val deviceControl = owners.deviceControl
    private val hiddenApps = owners.hiddenApps

    @Test
    fun originsRetainPolicyAcrossStopAndResume() = runTest(dispatcher) {
        for (origin in ConversationOrigin.entries) {
            val expected = if (origin == ConversationOrigin.OpenChat) DisplayPolicy.PhysicalAllowed else DisplayPolicy.VirtualOnly
            val owner = deviceControl.register(origin.displayPolicy)
            try {
                assertEquals(expected, deviceControl.displayPolicy(owner).assertSuccess())
                deviceControl.finish(owner)
                deviceControl.resume(owner)
                assertEquals(expected, deviceControl.displayPolicy(owner).assertSuccess())
            } finally { deviceControl.unregister(owner) }
        }
    }

    @Test
    fun ownerContextRetainsWorkingDirectoryUntilUnregistered() = runTest(dispatcher) {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly, "/projects/calendar/child")
        assertEquals("/projects/calendar/child", deviceControl.ownerContext(owner).assertSuccess().cwd)
        deviceControl.finish(owner).join()
        deviceControl.resume(owner, DisplayPolicy.PhysicalAllowed)
        val context = deviceControl.ownerContext(owner).assertSuccess()
        assertEquals("/projects/calendar/child", context.cwd)
        assertEquals(DisplayPolicy.PhysicalAllowed, context.policy)
        deviceControl.unregister(owner).join()
        assertEquals("invalid_owner", deviceControl.ownerContext(owner).assertFailure().code)
    }

    @Test
    fun completeBatchIsValidatedBeforeBackendEffects() = runTest(dispatcher) {
        val effects = mutableListOf<String>()
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any(), any(), any()) } coAnswers {
                val action = arg<DeviceAction>(3)
                effects += action.command
                return@coAnswers Result.Success(buildJsonObject { put("performed", true) })
            }
        }
        val owners = DeviceTestOwners(dispatcher, backend = backend, connectionState = MutableStateFlow(AdbConnectionState(connected = true)))
        val deviceControl = owners.deviceControl
        val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), deviceControl, owners.hiddenApps)
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            for (last in listOf(
                """{"command":"press","args":{"action":"home"}}""",
                """{"command":"intent","args":{"hidden":false}}""",
                """{"command":"type","args":{"value":42}}""",
                """{"command":"swipe","args":{"x1":0,"y1":0,"x2":0}}""",
            )) {
                val args = Json.parseToJsonElement("""{"actions":[{"command":"intent","args":{"package":"example.app"}},$last]}""").jsonObject
                router.execute(DeviceRequest("batch", owner, "batch", args)).assertFailure()
                assertTrue(effects.toString(), effects.isEmpty())
            }
            router.execute(DeviceRequest("launch", owner, "intent", buildJsonObject { put("package", "example.app") })).assertSuccess()
            assertEquals(listOf("intent"), effects)
        } finally {
            deviceControl.unregister(owner)
        }
    }

    @Test
    fun strictOwnerCannotSelectPhysicalScreenWithoutALaunch() = runTest(dispatcher) {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            repeat(2) {
                val error = hiddenApps.checkAvailable(owner, DisplayPolicy.VirtualOnly).assertFailure()
                assertEquals("hidden_target_required", error.code)
                hiddenApps.clear(owner)
                deviceControl.finish(owner)
                deviceControl.resume(owner)
            }
        } finally { deviceControl.unregister(owner) }
        val interactive = deviceControl.register(DisplayPolicy.PhysicalAllowed)
        try { hiddenApps.checkAvailable(interactive, DisplayPolicy.PhysicalAllowed).assertSuccess() } finally { deviceControl.unregister(interactive) }
    }
}
