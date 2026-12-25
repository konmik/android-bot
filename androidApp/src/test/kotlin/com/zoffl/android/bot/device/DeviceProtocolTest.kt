package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProtocolTest {
    @Test
    fun phoneCommandsFromTheAgentKeepTheirTargetCoordinatesAndTimeout() {
        val request = decodeDeviceRequest(
            """{"id":"tap-2","owner":"project","command":"tap","args":{"x":12,"y":34},"timeoutMs":500}""",
        ).assertSuccess()

        assertEquals("tap-2", request.id)
        assertEquals("project", request.owner)
        assertEquals(IncomingDeviceOperation.Control(ControlStep.Tap(12f, 34f, null, null), null), request.operation)
        assertEquals(500L, request.timeoutMs)
    }

    @Test
    fun commandsWithoutOptionalArgumentsStillHaveABoundedWait() {
        val request = decodeDeviceRequest("""{"id":"shot-1","owner":"chat","command":"screenshot"}""").assertSuccess()

        assertEquals(IncomingDeviceOperation.Control(ControlStep.Screenshot, null), request.operation)
        assertTrue("An omitted timeout must not wait forever", request.timeoutMs in 1..60_000)
    }

    @Test
    fun successfulRepliesLetTheAgentMatchTheCommandAndReadItsResult() {
        val reply = appJson.parseToJsonElement(encodeDeviceResponse("tap-2", Result.Success(DeviceResult.Released))).jsonObject

        assertEquals("tap-2", reply.getValue("id").jsonPrimitive.content)
        assertTrue(reply.getValue("ok").jsonPrimitive.boolean)
        assertTrue(reply.getValue("result").jsonObject.getValue("released").jsonPrimitive.boolean)
        assertNull(reply["error"])
    }

    @Test
    fun staleScreenshotRepliesTellTheAgentWhichCaptureMustBeReplaced() {
        val reply = appJson.parseToJsonElement(
            encodeDeviceResponse("tap-1", Result.Failure(DeviceError("stale_screenshot", "Take a new screenshot."))),
        ).jsonObject

        assertEquals("tap-1", reply.getValue("id").jsonPrimitive.content)
        assertEquals(false, reply.getValue("ok").jsonPrimitive.boolean)
        assertNull(reply["result"])
        assertEquals("stale_screenshot", reply.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertEquals("Take a new screenshot.", reply.getValue("error").jsonObject.getValue("message").jsonPrimitive.content)
    }
}
