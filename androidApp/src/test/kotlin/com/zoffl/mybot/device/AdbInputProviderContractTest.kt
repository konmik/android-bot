package com.zoffl.mybot.device

import com.zoffl.mybot.service.device.AdbInputProvider

import android.app.Application
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AdbInputProviderContractTest {
    @Test
    fun recoveryInformationRoundTripsAndClearRemovesIt() {
        val provider = provider()
        ShadowBinder.setCallingUid(2000)
        val recovery = Bundle().apply {
            putString("previous", "example/.Keyboard")
            putString("enabled", "example/.Keyboard:other/.Keyboard")
            putInt("focusTask", 17)
            putInt("controlledDisplay", 2)
            putInt("controlledTask", 20)
        }
        assertFalse(provider.call("prepare", null, recovery).containsKey("error"))
        val saved = provider.call("recovery", null, null)
        assertEquals("example/.Keyboard", saved.getString("previous"))
        assertEquals("example/.Keyboard:other/.Keyboard", saved.getString("enabled"))
        assertEquals(17, saved.getInt("focusTask"))
        assertEquals(2, saved.getInt("controlledDisplay"))
        assertEquals(20, saved.getInt("controlledTask"))
        assertFalse(provider.call("clear", null, null).containsKey("error"))
        val cleared = provider.call("recovery", null, null)
        assertEquals("", cleared.getString("previous"))
        assertEquals("", cleared.getString("enabled"))
        assertEquals(-1, cleared.getInt("focusTask"))
        assertEquals(-1, cleared.getInt("controlledDisplay"))
        assertEquals(-1, cleared.getInt("controlledTask"))
    }

    @Test
    fun rejectsOtherApplicationsAndIncompleteRequests() {
        val provider = provider()
        ShadowBinder.setCallingUid(12345)
        assertThrows(SecurityException::class.java) { provider.call("generation", null, null) }
        assertThrows(SecurityException::class.java) { provider.call("recover", null, null) }
        ShadowBinder.setCallingUid(2000)
        assertTrue(provider.call("prepare", null, null).containsKey("error"))
        assertTrue(provider.call("input", null, null).containsKey("error"))
        assertTrue(provider.call("unknown", null, Bundle()).containsKey("error"))
    }

    @Test
    fun interruptedInitializationDoesNotClearTheInterruptAndCanCompleteLater() {
        val provider = provider()
        ShadowBinder.setCallingUid(2000)
        Thread.currentThread().interrupt()
        try {
            assertEquals("Input action was interrupted.", provider.call("generation", null, null).getString("error"))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0L, provider.call("generation", null, null).getLong("generation", -1))
    }

    @Test
    fun failedInitializationReturnsAnErrorInsteadOfThrowing() {
        val leases = AdbInputLeases()
        val provider = AdbInputProvider({ throw IllegalStateException("Input unavailable") }, { leases })
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply { authority = "test.adb-input" })
        shadowOf(Looper.getMainLooper()).idle()
        ShadowBinder.setCallingUid(2000)
        assertEquals("Input unavailable", provider.call("generation", null, null).getString("error"))
    }

    @Test
    fun interruptedInputRequestIsCancelledBeforeItCanWrite() {
        val provider = provider()
        shadowOf(Looper.getMainLooper()).idle()
        ShadowBinder.setCallingUid(2000)
        Thread.currentThread().interrupt()
        try {
            assertEquals("Input action was interrupted.", provider.call("input", null, Bundle()).getString("error"))
        } finally { Thread.interrupted() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun applicationCanRequestRecoveryWithoutShellPrivileges() {
        val provider = provider()
        ShadowBinder.setCallingUid(Process.myUid())
        assertFalse(provider.call("recover", null, null).containsKey("error"))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun supportsOnlyTheCommandContract() {
        val provider = provider()
        val uri = Uri.parse("content://test.adb-input")
        assertNull(provider.getType(uri))
        assertThrows(UnsupportedOperationException::class.java) { provider.query(uri, null, null, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.insert(uri, ContentValues()) }
        assertThrows(UnsupportedOperationException::class.java) { provider.update(uri, ContentValues(), null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(uri, null, null) }
    }

    private fun provider(): AdbInputProvider {
        val leases = AdbInputLeases()
        val session = AdbInputSession(leases)
        return AdbInputProvider({ session }, { leases }).apply {
            attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply { authority = "test.adb-input" })
        }
    }
}
