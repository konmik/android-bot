package com.zoffl.mybot.device

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.decodeAdbReply

class AdbReplyTest {
    private fun frame(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun aSuccessfulNativeLaunchReturnsItsDisplayAndTask() {
        val value = frame("""{"id":"launch-1","ok":true,"result":{"displayId":7,"taskId":42}}""")
        assertEquals(frame("""{"displayId":7,"taskId":42}"""), decodeAdbReply(value).assertSuccess())
    }

    @Test
    fun anEmptyNativeResultRemainsAnEmptyObject() {
        assertEquals(Result.Success(buildJsonObject {}), decodeAdbReply(frame("""{"id":"ping-1","ok":true}""")))
    }

    @Test
    fun aNativeActionFailurePreservesItsCodeAndMessage() {
        assertEquals(DeviceError("user_takeover", "user_takeover"), decodeAdbReply(frame("""{"id":"capture-1","ok":false,"error":{"code":"user_takeover","message":"user_takeover"}}""")).assertFailure())
    }

    @Test
    fun aScreenUnlockFailureRetainsItsNativeStage() {
        val error = decodeAdbReply(frame("""{"id":"unlock-1","ok":false,"error":{"code":"screen_unlock_failed","stage":"dismiss-keyguard","message":"Screen unlock was not confirmed."}}""")).assertFailure()
        assertEquals(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed.", frame("""{"stage":"dismiss-keyguard"}""")), error)
    }

    @Test
    fun structuredFailureDetailsRemainStructured() {
        val error = decodeAdbReply(frame("""{"id":"tap-1","ok":false,"error":{"code":"stale_screenshot","message":"Take a new screenshot.","details":{"screenshotId":"old"}}}""")).assertFailure()
        assertEquals(frame("""{"screenshotId":"old"}"""), error.details)
    }

    @Test
    fun missingOrNullFailureTextUsesTheExistingBoundaryDefaults() {
        for (error in listOf("{}", """{"code":null,"message":null}""")) {
            assertEquals(DeviceError("hidden_launch_failed", "Hidden app control failed."), decodeAdbReply(frame("""{"id":"invalid-1","error":$error}""")).assertFailure())
        }
    }

    @Test
    fun nonObjectKnownReplyPayloadsKeepTheirNativeJsonFailure() {
        for (text in listOf("""{"id":"invalid-1","result":[]}""", """{"id":"invalid-1","error":[]} """, """{"id":"invalid-1","error":null}""")) {
            assertThrows(IllegalArgumentException::class.java) { decodeAdbReply(frame(text)).assertSuccess() }
        }
    }
}
