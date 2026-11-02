package com.zoffl.mybot.device

import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DeviceResponse

class DeviceProtocolTest {
    @Test
    fun phoneCommandsFromTheAgentKeepTheirTargetCoordinatesAndTimeout() {
        val request = appJson.decodeFromString<DeviceRequest>(
            """{"id":"tap-2","owner":"project","command":"tap","args":{"x":12,"y":34},"timeoutMs":500}""",
        )

        assertEquals("tap-2", request.id)
        assertEquals("project", request.owner)
        assertEquals("tap", request.command)
        assertEquals(appJson.parseToJsonElement("""{"x":12,"y":34}"""), request.args)
        assertEquals(500L, request.timeoutMs)
    }

    @Test
    fun commandsWithoutOptionalArgumentsStillHaveABoundedWait() {
        val request = appJson.decodeFromString<DeviceRequest>("""{"id":"back-1","owner":"chat","command":"back"}""")

        assertTrue(request.args.isEmpty())
        assertTrue("An omitted timeout must not wait forever", request.timeoutMs in 1..60_000)
    }

    @Test
    fun successfulRepliesLetTheAgentMatchTheCommandAndReadItsResult() {
        val response = DeviceResponse("tap-2", true, result = buildJsonObject { put("tapped", true) })
        val reply = appJson.parseToJsonElement(appJson.encodeToString(response)).jsonObject

        assertEquals("tap-2", reply.getValue("id").jsonPrimitive.content)
        assertTrue(reply.getValue("ok").jsonPrimitive.boolean)
        assertTrue(reply.getValue("result").jsonObject.getValue("tapped").jsonPrimitive.boolean)
        assertEquals(JsonNull, reply["error"])
    }

    @Test
    fun staleScreenshotRepliesTellTheAgentWhichCaptureMustBeReplaced() {
        val response = DeviceResponse("tap-1", false, error = DeviceError("stale_screenshot", "Take a new screenshot.",
            buildJsonObject { put("screenshotId", "old") }))
        val reply = appJson.parseToJsonElement(appJson.encodeToString(response)).jsonObject

        assertEquals("tap-1", reply.getValue("id").jsonPrimitive.content)
        assertEquals(false, reply.getValue("ok").jsonPrimitive.boolean)
        assertEquals(JsonNull, reply["result"])
        assertEquals("stale_screenshot", reply.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertEquals("Take a new screenshot.", reply.getValue("error").jsonObject.getValue("message").jsonPrimitive.content)
        assertEquals("old", reply.getValue("error").jsonObject.getValue("details").jsonObject.getValue("screenshotId").jsonPrimitive.content)
    }
}
