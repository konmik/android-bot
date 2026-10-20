package com.zoffl.mybot.device

import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
        val reply = JSONObject(appJson.encodeToString(response))

        assertEquals("tap-2", reply.getString("id"))
        assertTrue(reply.getBoolean("ok"))
        assertTrue(reply.getJSONObject("result").getBoolean("tapped"))
        assertTrue(reply.isNull("error"))
    }

    @Test
    fun staleScreenshotRepliesTellTheAgentWhichCaptureMustBeReplaced() {
        val response = DeviceResponse("tap-1", false, error = DeviceError("stale_screenshot", "Take a new screenshot.",
            buildJsonObject { put("screenshotId", "old") }))
        val reply = JSONObject(appJson.encodeToString(response))

        assertEquals("tap-1", reply.getString("id"))
        assertEquals(false, reply.getBoolean("ok"))
        assertTrue(reply.isNull("result"))
        assertEquals("stale_screenshot", reply.getJSONObject("error").getString("code"))
        assertEquals("Take a new screenshot.", reply.getJSONObject("error").getString("message"))
        assertEquals("old", reply.getJSONObject("error").getJSONObject("details").getString("screenshotId"))
    }
}
