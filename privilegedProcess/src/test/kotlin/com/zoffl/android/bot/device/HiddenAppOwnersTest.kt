package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenAppOwnersTest {
    @Test
    fun enforcesOwnerValidationBindingAndPolicyQueries() {
        val owners = HiddenAppOwners()
        assertTrue(owners.state.value.policies.isEmpty())
        assertEquals("adb_failed", owners.validateOwner("").assertFailure().code)
        assertEquals("adb_failed", owners.validateOwner("a".repeat(129)).assertFailure().code)
        assertEquals("adb_failed", owners.bind("", DisplayPolicy.VirtualOnly).assertFailure().code)
        assertEquals("adb_failed", owners.bind("first", null).assertFailure().code)
        assertEquals("invalid_owner", owners.requirePolicy("first").assertFailure().code)
        assertFalse(owners.allowsPhysical("first"))

        owners.bind("first", DisplayPolicy.VirtualOnly).assertSuccess()
        owners.bind("first", DisplayPolicy.VirtualOnly).assertSuccess()
        assertEquals(DisplayPolicy.VirtualOnly, owners.requirePolicy("first").assertSuccess())
        assertEquals(DisplayPolicy.VirtualOnly, owners.state.value.policies["first"])
        assertFalse(owners.allowsPhysical("first"))

        assertEquals("policy_denied", owners.bind("first", DisplayPolicy.PhysicalAllowed).assertFailure().code)
        assertEquals(DisplayPolicy.VirtualOnly, owners.requirePolicy("first").assertSuccess())

        owners.bind("second", DisplayPolicy.PhysicalAllowed).assertSuccess()
        assertTrue(owners.allowsPhysical("second"))
        assertEquals(2, owners.state.value.policies.size)

        owners.clear()
        assertTrue(owners.state.value.policies.isEmpty())
        assertEquals("invalid_owner", owners.requirePolicy("first").assertFailure().code)
        assertFalse(owners.allowsPhysical("second"))
    }
}
