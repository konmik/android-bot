package com.zoffl.mybot.ui.adb

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupStatusKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbSetupViewModelTest {
    @Test
    fun permissionFailuresRemainVisibleAfterRecreationUntilPairingStarts() {
        val saved = SavedStateHandle()
        val first = AdbSetupViewModel(saved)
        assertFalse(first.permissionsResult(false))
        val restored = AdbSetupViewModel(saved)
        val pairing = PairingStatus("Connecting", kind = AdbSetupStatusKind.Progress)
        val blocked = restored.presentation(connected = false, enabled = true, pairing = pairing)
        assertEquals(AdbSetupConnection.Waiting, blocked.connection)
        assertEquals("Allow notifications and local network access to pair this phone.", blocked.status)
        assertEquals(AdbSetupStatusKind.Error, blocked.kind)
        assertTrue(restored.startPairing(true))
        assertEquals("Connecting", restored.presentation(false, true, pairing).status)
    }

    @Test
    fun requestsOnlyMissingPermissionsAndPreservesTheConnectedStatus() {
        val model = AdbSetupViewModel(SavedStateHandle())
        assertEquals(emptyList<String>(), model.requiredPermissions(true, true))
        assertEquals(listOf("android.permission.ACCESS_LOCAL_NETWORK"), model.requiredPermissions(true, false))
        val hidden = PairingStatus("Background notice", showOnScreen = false)
        assertEquals(AdbSetupConnection.Connected, model.presentation(true, false, hidden).connection)
        assertEquals("", model.presentation(true, false, hidden).status)
    }
}
