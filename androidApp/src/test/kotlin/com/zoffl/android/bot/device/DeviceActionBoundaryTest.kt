package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import android.app.Application
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.LaunchResult
import com.zoffl.android.bot.gateway.device.ScreenshotResult
import com.zoffl.android.bot.gateway.device.controlStepCommand
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputLease
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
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
    fun intentLaunchDefaultsToHiddenAndAllowsMainScreenOptInOnlyWhenPhysicalAllowed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val backend = mockBackend()
        val control = createControl(dispatcher, backend)
        val socketGateway = mockk<DeviceSocketGateway> { every { events } returns emptyFlow() }
        val router = DeviceCommandHandler(mockk(), mockk(), mockk(), mockk(), control, mockk(), mockAppAnalytics(), socketGateway, mockDispatchers(dispatcher))
        val owner = control.register(DisplayPolicy.PhysicalAllowed)

        val defaultRequest = decodeDeviceRequest(
            """{"id":"req-1","owner":"$owner","command":"intent","args":{"package":"com.example"}}""",
        ).assertSuccess()
        router.execute(defaultRequest).assertSuccess()
        coVerify(exactly = 1) { backend.launchIntent(owner, DisplayPolicy.PhysicalAllowed, ActionDisplay.Hidden, any()) }

        val mainScreenRequest = decodeDeviceRequest(
            """{"id":"req-2","owner":"$owner","command":"intent","args":{"package":"com.example","hidden":false}}""",
        ).assertSuccess()
        router.execute(mainScreenRequest).assertSuccess()
        coVerify(exactly = 1) { backend.launchIntent(owner, DisplayPolicy.PhysicalAllowed, ActionDisplay.Physical, any()) }

        control.resume(owner, DisplayPolicy.VirtualOnly)
        assertEquals("policy_denied", router.execute(mainScreenRequest).assertFailure().code)
        coVerify(exactly = 1) { backend.launchIntent(owner, any(), ActionDisplay.Physical, any()) }
        control.unregister(owner)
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
        lateinit var outcome: Result<String, DeviceError>
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val control = createControl(dispatcher, mockBackend())
            val owner = control.register(policy)
            val decoded = decodeDeviceRequest("""{"id":"req","owner":"$owner","command":"$command","args":$source}""")
            outcome = when (decoded) {
                is Result.Failure -> Result.Failure(decoded.error.error)
                is Result.Success -> {
                    val socketGateway = mockk<DeviceSocketGateway> { every { events } returns emptyFlow() }
                    val router = DeviceCommandHandler(mockk(), mockk(), mockk(), mockk(), control, mockk(), mockAppAnalytics(), socketGateway, mockDispatchers(dispatcher))
                    when (val result = router.execute(decoded.value)) {
                        is Result.Failure -> result
                        is Result.Success -> Result.Success(controlStepCommand((decoded.value.operation as IncomingDeviceOperation.Control).step))
                    }
                }
            }
            control.unregister(owner)
        }
        return outcome
    }

    private fun mockBackend(): DeviceAdbBackend = mockk {
        every { forget(any()) } returns Unit
        coEvery { launchIntent(any(), any(), any(), any()) } returns Result.Success(LaunchResult(true))
        coEvery { screenshot(any(), any()) } returns Result.Success(ScreenshotResult("shot", 0, 0, "/p.png", 10, 10, 10, 10, 1.0, 1.0))
        coEvery { tap(any(), any(), any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { longPress(any(), any(), any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { swipe(any(), any(), any(), any(), any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { type(any(), any(), any(), any()) } returns Result.Success(Unit)
        coEvery { editorAction(any(), any(), any()) } returns Result.Success(Unit)
        coEvery { press(any(), any(), any()) } returns Result.Success(Unit)
        coEvery { waitForIdle(any(), any(), any()) } returns Result.Success(Unit)
    }

    private fun createControl(dispatcher: CoroutineDispatcher, backend: DeviceAdbBackend): AndroidDeviceControl {
        val dispatchers = mockDispatchers(dispatcher)
        val connection = mockk<AdbConnection> {
            every { state } returns MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 0)).asStateFlow()
        }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow()
        }
        val hiddenApps = mockk<HiddenApps> {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Hidden)
            coEvery { release(any()) } returns Result.Success(Unit)
        }
        val credentials = mockk<ScreenCredentials> {
            coEvery { requireUnlocked(any()) } returns Result.Success(Unit)
        }
        val inputSession = mockk<AdbInputSession>(relaxUnitFun = true) {
            every { beginLease(any()) } returns AdbInputLease("lease", Long.MAX_VALUE)
        }
        return AndroidDeviceControl(connection, setup, hiddenApps, backend, inputSession, credentials, DeviceControlLeases(), dispatchers)
    }
}
