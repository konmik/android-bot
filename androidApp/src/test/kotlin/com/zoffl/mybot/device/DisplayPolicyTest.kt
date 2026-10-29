package com.zoffl.mybot.device

import com.zoffl.mybot.chat.ConversationOrigin
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DisplayPolicyTest {
    @Test
    fun originsRetainPolicyAcrossStopAndResume() {
        for (origin in ConversationOrigin.entries) {
            val expected = if (origin == ConversationOrigin.OpenChat) DisplayPolicy.PhysicalAllowed else DisplayPolicy.VirtualOnly
            val owner = DeviceControl.register(origin.displayPolicy)
            try {
                assertEquals(expected, DeviceControl.displayPolicy(owner).assertSuccess())
                DeviceControl.finish(owner)
                DeviceControl.resume(owner)
                assertEquals(expected, DeviceControl.displayPolicy(owner).assertSuccess())
            } finally { DeviceControl.unregister(owner) }
        }
    }

    @Test
    fun completeBatchIsValidatedBeforeBackendEffects() = runBlocking {
        val effects = mutableListOf<String>()
        val backend = object : DeviceBackend {
            override suspend fun execute(owner: String, command: String, args: JsonObject): Result<JsonElement, DeviceError> {
                effects += command
                return Result.Success(buildJsonObject { put("performed", true) })
            }
        }
        DeviceControl.attach(backend)
        val owner = DeviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            for (last in listOf(
                """{"command":"press","args":{"action":"home"}}""",
                """{"command":"intent","args":{"hidden":false}}""",
                """{"command":"type","args":{"value":42}}""",
                """{"command":"swipe","args":{"x1":0,"y1":0,"x2":0}}""",
            )) {
                val args = Json.parseToJsonElement("""{"actions":[{"command":"intent","args":{"package":"example.app"}},$last]}""").jsonObject
                DeviceControl.execute(DeviceRequest("batch", owner, "batch", args)).assertFailure()
                assertTrue(effects.toString(), effects.isEmpty())
            }
            DeviceControl.execute(DeviceRequest("launch", owner, "intent", buildJsonObject { put("package", "example.app") })).assertSuccess()
            assertEquals(listOf("intent"), effects)
        } finally {
            DeviceControl.unregister(owner)
            DeviceControl.detach(backend)
        }
    }

    @Test
    fun strictOwnerCannotSelectPhysicalScreenWithoutALaunch() = runBlocking {
        val owner = DeviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            repeat(2) {
                val error = HiddenApps.display(owner).assertFailure()
                assertEquals("hidden_target_required", error.code)
                HiddenApps.clear(owner)
                DeviceControl.finish(owner)
                DeviceControl.resume(owner)
            }
        } finally { DeviceControl.unregister(owner) }
        val interactive = DeviceControl.register(DisplayPolicy.PhysicalAllowed)
        try { assertEquals(0, HiddenApps.display(interactive).assertSuccess()) } finally { DeviceControl.unregister(interactive) }
    }
}
