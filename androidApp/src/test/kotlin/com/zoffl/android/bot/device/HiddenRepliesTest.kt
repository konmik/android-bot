package com.zoffl.android.bot.device

import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.validateHiddenLaunchEnvelope
import com.zoffl.android.bot.gateway.device.validateScreenUnlockEnvelope

class HiddenRepliesTest {
    @Test
    fun launchRequiresAnIntegerDisplayAndTaskWithAPositiveDisplayId() {
        for ((source, message) in listOf(
            "{}" to "Android did not return a hidden display.",
            """{"displayId":{},"taskId":1}""" to "Android did not return a hidden display.",
            """{"displayId":[],"taskId":1}""" to "Android did not return a hidden display.",
            """{"displayId":null,"taskId":1}""" to "Android did not return a hidden display.",
            """{"displayId":true,"taskId":1}""" to "Android did not return a hidden display.",
            """{"displayId":1.5,"taskId":1}""" to "Android did not return a hidden display.",
            """{"displayId":2147483648,"taskId":1}""" to "Android did not return a hidden display.",
            """{"displayId":1}""" to "Android did not return an app task.",
            """{"displayId":1,"taskId":{}}""" to "Android did not return an app task.",
            """{"displayId":1,"taskId":[]}""" to "Android did not return an app task.",
            """{"displayId":1,"taskId":null}""" to "Android did not return an app task.",
            """{"displayId":1,"taskId":false}""" to "Android did not return an app task.",
            """{"displayId":1,"taskId":2.5}""" to "Android did not return an app task.",
            """{"displayId":1,"taskId":2147483648}""" to "Android did not return an app task.",
            """{"displayId":0,"taskId":1}""" to "Android did not create a hidden display.",
            """{"displayId":-1,"taskId":1}""" to "Android did not create a hidden display.",
            """{"displayId":0}""" to "Android did not return an app task.",
        )) {
            val error = validateHiddenLaunchEnvelope("""{"result":$source}""").assertFailure()
            assertEquals(source, DeviceError("hidden_launch_failed", message), error)
        }
        for (source in listOf("""{"displayId":1,"taskId":1,"generation":1}""", """{"displayId":"2","taskId":"3","generation":"1"}""",
            """{"displayId":2147483647,"taskId":0,"generation":1}""", """{"displayId":1,"taskId":-1,"generation":1}""")) {
            validateHiddenLaunchEnvelope("""{"result":$source}""").assertSuccess()
        }
    }

    @Test
    fun launchRequiresAPositiveIntegerPoolGenerationForTargetIdentity() {
        for (source in listOf("""{"displayId":1,"taskId":1}""",
            """{"displayId":1,"taskId":1,"generation":null}""",
            """{"displayId":1,"taskId":1,"generation":{}}""",
            """{"displayId":1,"taskId":1,"generation":[]}""",
            """{"displayId":1,"taskId":1,"generation":true}""",
            """{"displayId":1,"taskId":1,"generation":1.5}""",
            """{"displayId":1,"taskId":1,"generation":0}""",
            """{"displayId":1,"taskId":1,"generation":-1}""",
            """{"displayId":1,"taskId":1,"generation":9223372036854775808}""")) {
            assertEquals(DeviceError("hidden_launch_failed", "Android did not return a hidden display generation."),
                validateHiddenLaunchEnvelope("""{"result":$source}""").assertFailure())
        }
    }

    @Test
    fun unlockRequiresTheExistingTrueConfirmationValue() {
        for (source in listOf("{}", """{"unlocked":null}""", """{"unlocked":false}""", """{"unlocked":1}""",
            """{"unlocked":{}}""", """{"unlocked":[]}""", """{"unlocked":"TRUE"}""")) {
            assertEquals(source, DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."),
                validateScreenUnlockEnvelope("""{"result":$source}""").assertFailure())
        }
        for (source in listOf("""{"unlocked":true}""", """{"unlocked":"true"}""")) {
            validateScreenUnlockEnvelope("""{"result":$source}""").assertSuccess()
        }
    }
}
