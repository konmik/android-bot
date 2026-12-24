package com.zoffl.android.bot.device

import android.app.Application
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.controlStepCommand
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.service.device.DeviceCommandRouter
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class DeviceActionBoundaryTest {
    @Test
    fun malformedFlagsCannotSelectADisplayOrEnableAnIdleWait() {
        for (value in listOf("null", "[]", "{}", "\"true\"", "1")) {
            rejects("screenshot", """{"hidden":$value}""")
            rejects("wait", """{"idle":$value}""")
        }
        for (source in listOf("{}", """{"idle":false}""")) rejects("wait", source, code = "disabled")
        accepts("screenshot", """{"hidden":true}""")
        accepts("screenshot", """{"hidden":false}""")
    }

    @Test
    fun inputCommandsRejectMissingOrMalformedRequiredStrings() {
        for ((command, field) in listOf("type" to "value", "press" to "action")) {
            rejects(command, "{}")
            for (value in listOf("null", "[]", "{}", "true", "1")) rejects(command, """{"$field":$value}""")
        }
        rejects("press", """{"action":"unknown"}""")
        rejects("editor-action", """{"action":null}""")
        accepts("type", """{"value":""}""")
        accepts("editor-action", "{}")
    }

    @Test
    fun virtualPolicyAllowsBackButRejectsPhysicalActionsAndMalformedActions() {
        rejects("press", "{}", DisplayPolicy.VirtualOnly)
        rejects("press", """{"action":[]}""", DisplayPolicy.VirtualOnly)
        rejects("press", """{"action":"home"}""", DisplayPolicy.VirtualOnly, "policy_denied")
        rejects("screenshot", """{"hidden":false}""", DisplayPolicy.VirtualOnly, "policy_denied")
        accepts("press", """{"action":"back"}""", DisplayPolicy.VirtualOnly)
        accepts("screenshot", "{}", DisplayPolicy.VirtualOnly)
    }

    @Test
    fun coordinatesRequireFiniteNonnegativeNumbersAndOptionalScreenshotIdsAreStrings() {
        for (value in listOf("null", "[]", "{}", "\"1\"", "true", "1e300", "-1")) {
            rejects("tap", """{"x":$value,"y":0}""")
        }
        rejects("tap", """{"y":0}""")
        rejects("tap", """{"x":0}""")
        rejects("swipe", """{"x1":0,"y1":0,"x2":1}""")
        rejects("tap", """{"x":0,"y":0,"screenshotId":[]}""")
        accepts("tap", """{"x":0,"y":0,"screenshotId":"frame"}""")
        accepts("swipe", """{"x1":0,"y1":0,"x2":1.5,"y2":2.5}""")
    }

    @Test
    fun durationsRequireIntegersWithinTheDocumentedBounds() {
        for ((command, prefix, name, minimum, maximum) in listOf(
            Bounds("tap", "\"x\":0,\"y\":0", "durationMs", 1, 5000),
            Bounds("wait", "\"idle\":true", "quietMs", 50, 10000),
        )) {
            for (value in listOf("null", "[]", "{}", "\"50\"", "true", "1.5", "2147483648", "${minimum - 1}", "${maximum + 1}")) {
                rejects(command, "{$prefix,\"$name\":$value}")
            }
            accepts(command, "{$prefix}")
            accepts(command, "{$prefix,\"$name\":$minimum}")
            accepts(command, "{$prefix,\"$name\":$maximum}")
        }
    }

    @Test
    fun intentCategoriesAndExtrasRejectCompoundValuesWithoutRejectingPrimitiveExtras() {
        for (value in listOf("null", "{}", "[null]", "[1]", "[{}]", "[[]]")) rejects("intent", """{"categories":$value}""")
        for (value in listOf("null", "[]", "{\"value\":{}}", "{\"value\":[]}")) rejects("intent", """{"extras":$value}""")
        for (field in listOf("uri", "action", "data", "type", "package", "component")) rejects("intent", """{"$field":[]}""")
        accepts("intent", """{"categories":[],"extras":{}}""")
        accepts("intent", """{"categories":["example.OPEN"],"extras":{"empty":null,"name":"value","count":1,"ratio":1.5,"enabled":true}}""")
    }

    @Test
    fun malformedIntentAddressesAndUnknownCommandsAreRejectedBeforeDispatch() {
        rejects("intent", """{"component":"not-a-component"}""")
        rejects("intent", """{"uri":"intent:#Intent;action=example.OPEN"}""")
        rejects("unknown-command", "{}", code = "invalid_request")
        accepts("intent", """{"component":"com.example/.MainActivity"}""")
        accepts("intent", """{"uri":"intent:#Intent;action=example.OPEN;end"}""")
    }

    @Test
    fun intentLaunchDefaultsToHiddenAndAllowsMainScreenOptInOnlyWhenPhysicalAllowed() {
        val control = mockk<AndroidDeviceControl>()
        val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), control, mockk(), mockAnalyticsTracker())

        every { control.displayPolicy("owner") } returns Result.Success(DisplayPolicy.PhysicalAllowed)
        coEvery { control.executeStep("owner", any(), any(), any()) } returns Result.Success(DeviceResult.Completed)

        val defaultRequest = decodeDeviceRequest(
            """{"id":"req-1","owner":"owner","command":"intent","args":{"package":"com.example"}}""",
        ).assertSuccess()
        runBlocking { router.execute(defaultRequest) }.assertSuccess()
        coVerify(exactly = 1) { control.executeStep("owner", any(), ActionDisplay.Hidden, any()) }

        val mainScreenRequest = decodeDeviceRequest(
            """{"id":"req-2","owner":"owner","command":"intent","args":{"package":"com.example","hidden":false}}""",
        ).assertSuccess()
        runBlocking { router.execute(mainScreenRequest) }.assertSuccess()
        coVerify(exactly = 1) { control.executeStep("owner", any(), ActionDisplay.Physical, any()) }

        every { control.displayPolicy("owner") } returns Result.Success(DisplayPolicy.VirtualOnly)
        assertEquals("policy_denied", runBlocking { router.execute(mainScreenRequest) }.assertFailure().code)
        coVerify(exactly = 1) { control.executeStep("owner", any(), ActionDisplay.Physical, any()) }
    }

    @Test
    fun selectorsAreRejectedBeforeParsingTheirValuesOrDispatching() {
        for (field in listOf("ref", "text", "description", "resourceId", "until")) {
            rejects("screenshot", """{"$field":null}""", code = "disabled")
            rejects("tap", """{"$field":{},"x":-1}""", code = "disabled")
        }
    }

    private data class Bounds(val command: String, val prefix: String, val name: String, val minimum: Int, val maximum: Int)

    private fun rejects(command: String, source: String, policy: DisplayPolicy = DisplayPolicy.PhysicalAllowed, code: String = "invalid_arguments") {
        assertEquals("$command $source", code, validate(policy, command, source).assertFailure().code)
    }

    private fun accepts(command: String, source: String, policy: DisplayPolicy = DisplayPolicy.PhysicalAllowed) {
        assertEquals(command, validate(policy, command, source).assertSuccess())
    }

    private fun validate(policy: DisplayPolicy, command: String, source: String): Result<String, DeviceError> {
        val decoded = decodeDeviceRequest("""{"id":"req","owner":"owner","command":"$command","args":$source}""")
        val request = when (decoded) {
            is Result.Failure -> return Result.Failure(decoded.error.error)
            is Result.Success -> decoded.value
        }
        val control = mockk<AndroidDeviceControl> {
            every { displayPolicy("owner") } returns Result.Success(policy)
            coEvery { executeStep("owner", any(), any(), any()) } returns Result.Success(DeviceResult.Completed)
        }
        val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), control, mockk(), mockAnalyticsTracker())
        return when (val outcome = runBlocking { router.execute(request) }) {
            is Result.Failure -> outcome
            is Result.Success -> Result.Success(controlStepCommand((request.operation as IncomingDeviceOperation.Control).step))
        }
    }
}
