package com.zoffl.mybot.settings

import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.readiness.Readiness
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsReadinessTest {
    @Test fun credentialReadinessRequiresAnExplicitStoredChoice() {
        assertEquals(Readiness.Loading, CredentialStatus.Loading.readiness)
        assertEquals(Readiness.NotSetUp, CredentialStatus.Missing.readiness)
        assertEquals(Readiness.NotSetUp, CredentialStatus.NeedsAttention(CredentialKind.Pin).readiness)
        for (kind in CredentialKind.entries) {
            assertEquals(Readiness.Ready(kind), CredentialStatus.Stored(kind).readiness)
        }
    }

    @Test fun deviceReadinessCarriesTheConnectedState() {
        val disconnected = DeviceControlState()
        assertEquals(Readiness.NotSetUp, disconnected.readiness)
        val connected = disconnected.copy(connected = true)
        assertEquals(Readiness.Ready(connected), connected.readiness)
        assertEquals(Readiness.NotSetUp, connected.copy(connected = false).readiness)
    }
}
