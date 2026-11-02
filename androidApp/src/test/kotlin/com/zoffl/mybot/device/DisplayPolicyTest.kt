package com.zoffl.mybot.device

import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy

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
    fun completeBatchIsValidatedBeforeBackendEffects() = runTest(dispatcher) {
        val effects = mutableListOf<String>()
        val backend = object : DeviceBackend {
            override suspend fun execute(owner: String, command: String, args: JsonObject): Result<JsonElement, DeviceError> {
                effects += command
                return Result.Success(buildJsonObject { put("performed", true) })
            }
        }
        deviceControl.attach(backend)
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            for (last in listOf(
                """{"command":"press","args":{"action":"home"}}""",
                """{"command":"intent","args":{"hidden":false}}""",
                """{"command":"type","args":{"value":42}}""",
                """{"command":"swipe","args":{"x1":0,"y1":0,"x2":0}}""",
            )) {
                val args = Json.parseToJsonElement("""{"actions":[{"command":"intent","args":{"package":"example.app"}},$last]}""").jsonObject
                deviceControl.execute(DeviceRequest("batch", owner, "batch", args)).assertFailure()
                assertTrue(effects.toString(), effects.isEmpty())
            }
            deviceControl.execute(DeviceRequest("launch", owner, "intent", buildJsonObject { put("package", "example.app") })).assertSuccess()
            assertEquals(listOf("intent"), effects)
        } finally {
            deviceControl.unregister(owner)
            deviceControl.detach(backend)
        }
    }

    @Test
    fun strictOwnerCannotSelectPhysicalScreenWithoutALaunch() = runTest(dispatcher) {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            repeat(2) {
                val error = hiddenApps.checkAvailable(owner).assertFailure()
                assertEquals("hidden_target_required", error.code)
                hiddenApps.clear(owner)
                deviceControl.finish(owner)
                deviceControl.resume(owner)
            }
        } finally { deviceControl.unregister(owner) }
        val interactive = deviceControl.register(DisplayPolicy.PhysicalAllowed)
        try { hiddenApps.checkAvailable(interactive).assertSuccess() } finally { deviceControl.unregister(interactive) }
    }
}
