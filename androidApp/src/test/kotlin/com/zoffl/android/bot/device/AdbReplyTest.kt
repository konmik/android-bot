package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.decodeAdbReply
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import org.junit.Assert.assertEquals
import org.junit.Test

class AdbReplyTest {
    @Test
    fun aSuccessfulNativeLaunchReturnsItsDisplayAndTask() {
        val value = """{"id":"launch-1","ok":true,"result":{"displayId":7,"taskId":42}}"""
        assertEquals(value, decodeAdbReply(value).assertSuccess())
    }

    @Test
    fun anEmptyNativeResultRemainsAnEmptyObject() {
        val value = """{"id":"ping-1","ok":true}"""
        assertEquals(value, decodeAdbReply(value).assertSuccess())
    }

    @Test
    fun aNativeActionFailurePreservesItsCodeAndMessage() {
        assertEquals(DeviceError("user_takeover", "user_takeover"), decodeAdbReply("""{"id":"capture-1","ok":false,"error":{"code":"user_takeover","message":"user_takeover"}}""").assertFailure())
    }

    @Test
    fun aScreenUnlockFailureRetainsItsNativeStage() {
        val error = decodeAdbReply("""{"id":"unlock-1","ok":false,"error":{"code":"screen_unlock_failed","stage":"dismiss-keyguard","message":"Screen unlock was not confirmed."}}""").assertFailure()
        assertEquals(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."), error)
    }

    @Test
    fun structuredFailureDetailsRemainStructured() {
        val error = decodeAdbReply("""{"id":"tap-1","ok":false,"error":{"code":"stale_screenshot","message":"Take a new screenshot.","details":{"screenshotId":"old"}}}""").assertFailure()
        assertEquals(DeviceError("stale_screenshot", "Take a new screenshot."), error)
    }

    @Test
    fun missingOrNullFailureTextUsesTheExistingBoundaryDefaults() {
        for (error in listOf("{}", """{"code":null,"message":null}""")) {
            assertEquals(DeviceError("hidden_launch_failed", "Hidden app control failed."), decodeAdbReply("""{"id":"invalid-1","error":$error}""").assertFailure())
        }
    }

    @Test
    fun nonObjectReplyPayloadsReturnACommandError() {
        for (text in listOf("""{"id":"invalid-1","result":[]}""", """{"id":"invalid-1","error":[]} """, """{"id":"invalid-1","error":null}""")) {
            assertEquals(DeviceError("adb_failed", "Invalid Android debugging response."), decodeAdbReply(text).assertFailure())
        }
    }
}
