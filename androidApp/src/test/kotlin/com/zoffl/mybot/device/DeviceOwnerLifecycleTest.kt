package com.zoffl.mybot.device

import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceOwnerLifecycleTest {
    @Test
    fun removingOneDisconnectedOwnerPreservesTheOtherOwnersSetupRequest() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val first = control.register(DisplayPolicy.VirtualOnly)
        val second = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            for (owner in listOf(first, second)) {
                assertEquals("disconnected", control.execute(DeviceRequest(owner, owner, "screenshot")).assertFailure().code)
            }
            assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(first, second))), control.state.value)
            control.unregister(first).join()
            assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(second))), control.state.value)
            control.resume(first, DisplayPolicy.PhysicalAllowed)
            assertEquals("invalid_owner", control.displayPolicy(first).assertFailure().code)
            assertEquals("invalid_owner", control.execute(DeviceRequest("retired", first, "status")).assertFailure().code)
            val status = control.execute(DeviceRequest("remaining", second, "status")).assertSuccess().jsonObject
            assertEquals("false", status.getValue("connected").jsonPrimitive.content)
            assertEquals("false", status.getValue("active").jsonPrimitive.content)
            assertEquals("false", status.getValue("stopped").jsonPrimitive.content)
            control.unregister(second).join()
            assertEquals(Readiness.NotSetUp, control.state.value)
        } finally { control.unregister(first).join(); control.unregister(second).join() }
    }
}
