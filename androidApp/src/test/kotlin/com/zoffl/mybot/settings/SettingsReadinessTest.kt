package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.device.DeviceBackend
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.testDeviceControl
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsReadinessTest {
    @Test fun disconnectedCommandsPublishTheOwnerRequiringSetup() = runTest {
        val control = testDeviceControl(StandardTestDispatcher(testScheduler))
        assertEquals(Readiness.NotSetUp, control.state.value)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)

        val error = control.execute(DeviceRequest("request", owner, "screenshot")).assertFailure()

        assertEquals("disconnected", error.code)
        assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(owner))), control.state.value)
        control.unregister(owner).join()
        assertEquals(Readiness.NotSetUp, control.state.value)
    }

    @Test fun operationalDataExistsOnlyWhileTheBackendIsReady() = runTest {
        val control = testDeviceControl(StandardTestDispatcher(testScheduler))
        val backend = object : DeviceBackend {
            override suspend fun execute(owner: String, command: String, args: JsonObject): Result<JsonElement, DeviceError> =
                Result.Success(buildJsonObject {})
        }
        control.attach(backend)
        assertEquals(Readiness.Ready(DeviceControlState()), control.state.value)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        control.execute(DeviceRequest("request", owner, "screenshot")).assertSuccess()
        assertEquals(Readiness.Ready(DeviceControlState(active = true)), control.state.value)

        control.detach(backend)

        assertEquals(Readiness.NotSetUp, control.state.value)
        assertEquals("disconnected", control.execute(DeviceRequest("next", owner, "screenshot")).assertFailure().code)
        control.unregister(owner).join()
    }
}
