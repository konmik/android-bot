package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.LaunchResult
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.handler.device.DeviceCommandHandler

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
                assertEquals(expected, deviceControl.ownerContext(owner).assertSuccess().policy)
                deviceControl.finish(owner)
                deviceControl.resume(owner)
                assertEquals(expected, deviceControl.ownerContext(owner).assertSuccess().policy)
            } finally { deviceControl.unregister(owner) }
        }
    }

    @Test
    fun ownerContextRetainsWorkingDirectoryUntilUnregistered() = runTest(dispatcher) {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly, "/projects/calendar/child")
        assertEquals("/projects/calendar/child", deviceControl.ownerContext(owner).assertSuccess().cwd)
        deviceControl.finish(owner)
        deviceControl.resume(owner, DisplayPolicy.PhysicalAllowed)
        val context = deviceControl.ownerContext(owner).assertSuccess()
        assertEquals("/projects/calendar/child", context.cwd)
        assertEquals(DisplayPolicy.PhysicalAllowed, context.policy)
        deviceControl.unregister(owner)
        assertEquals("invalid_owner", deviceControl.ownerContext(owner).assertFailure().code)
    }

    @Test
    fun completeBatchIsValidatedBeforeBackendEffects() = runTest(dispatcher) {
        val effects = mutableListOf<String>()
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { launchIntent(any(), any(), any(), any()) } coAnswers {
                effects += "intent"
                Result.Success(LaunchResult(true))
            }
            coEvery { press(any(), any(), any()) } coAnswers { effects += "press"; Result.Success(Unit) }
            coEvery { type(any(), any(), any(), any()) } coAnswers { effects += "type"; Result.Success(Unit) }
            coEvery { swipe(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { effects += "swipe"; Result.Success(Unit) }
        }
        val owners = DeviceTestOwners(dispatcher, backend = backend, connectionState = MutableStateFlow(AdbConnectionState.Connected(generation = 0)))
        val deviceControl = owners.deviceControl
        val socketGateway = mockk<DeviceSocketGateway> { every { events } returns emptyFlow() }
        val router = DeviceCommandHandler(mockk(), mockk(), mockk(), mockk(), deviceControl, owners.hiddenApps, mockAppAnalytics(), socketGateway, mockDispatchers(dispatcher))
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        suspend fun dispatch(command: String, args: String): Result<DeviceResult, DeviceError> =
            when (val decoded = decodeDeviceRequest("""{"id":"req","owner":"$owner","command":"$command","args":$args}""")) {
                is Result.Failure -> Result.Failure(decoded.error.error)
                is Result.Success -> router.execute(decoded.value)
            }
        try {
            for (last in listOf(
                """{"command":"press","args":{"action":"home"}}""",
                """{"command":"intent","args":{"hidden":false}}""",
                """{"command":"type","args":{"value":42}}""",
                """{"command":"swipe","args":{"x1":0,"y1":0,"x2":0}}""",
            )) {
                dispatch("batch", """{"actions":[{"command":"intent","args":{"package":"example.app"}},$last]}""").assertFailure()
                assertTrue(effects.toString(), effects.isEmpty())
            }
            dispatch("intent", """{"package":"example.app"}""").assertSuccess()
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
