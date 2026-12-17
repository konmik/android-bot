package com.zoffl.mybot.device

import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.view.Surface
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.gateway.device.AdbInputRecoveryStore
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder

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
        }
        assertFalse(provider.call("prepare", null, recovery).containsKey("error"))
        val saved = provider.call("recovery", null, null)
        assertEquals("example/.Keyboard", saved.getString("previous"))
        assertEquals("example/.Keyboard:other/.Keyboard", saved.getString("enabled"))
        assertEquals(setOf("previous", "enabled"), saved.keySet())
        assertFalse(provider.call("clear", null, null).containsKey("error"))
        val cleared = provider.call("recovery", null, null)
        assertEquals("", cleared.getString("previous"))
        assertEquals("", cleared.getString("enabled"))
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
    fun failedInitializationReturnsAnErrorInsteadOfThrowing() {
        val dispatcher = Dispatchers.Unconfined
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val store = AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), mockDispatchers(dispatcher))
        val previewSurface = PreviewSurfaceGateway()
        val provider = AdbInputProvider(
            lazy { throw IllegalStateException("Input unavailable") },
            lazyOf(leases),
            lazyOf(store),
            lazyOf(mockDispatchers(dispatcher)),
            lazyOf(previewSurface),
        )
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply { authority = "test.adb-input" })
        ShadowBinder.setCallingUid(2000)
        assertEquals("Input unavailable", provider.call("generation", null, null).getString("error"))
    }

    @Test
    fun interruptedCallsDoNotClearTheInterruptAndCanCompleteLater() {
        val provider = provider()
        ShadowBinder.setCallingUid(2000)
        Thread.currentThread().interrupt()
        try {
            assertEquals("Input action was interrupted.", provider.call("generation", null, null).getString("error"))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        assertEquals(0L, provider.call("generation", null, null).getLong("generation", -1))
    }

    @Test
    fun applicationCanRequestRecoveryWithoutShellPrivileges() {
        val provider = provider()
        ShadowBinder.setCallingUid(Process.myUid())
        assertFalse(provider.call("recover", null, null).containsKey("error"))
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

    @Test
    fun previewSurfaceCallReturnsAttachedValidSurfaceAndClearsOnDetach() {
        val gateway = PreviewSurfaceGateway()
        val provider = provider(gateway)
        ShadowBinder.setCallingUid(2000)

        assertNull(provider.call("preview-surface", null, Bundle()).getParcelable("surface", Surface::class.java))

        val surface = mockk<Surface> {
            every { isValid } returns true
        }
        gateway.attach(surface)
        assertSame(surface, provider.call("preview-surface", null, Bundle()).getParcelable("surface", Surface::class.java))

        gateway.detach(surface)
        assertNull(provider.call("preview-surface", null, Bundle()).getParcelable("surface", Surface::class.java))
    }

    private fun provider(previewSurface: PreviewSurfaceGateway = PreviewSurfaceGateway()): AdbInputProvider {
        val dispatcher = Dispatchers.Unconfined
        val app = RuntimeEnvironment.getApplication()
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val session = AdbInputSession(leases, mockDispatchers(dispatcher))
        val store = AdbInputRecoveryStore(app, mockDispatchers(dispatcher))
        return AdbInputProvider(session, leases, store, mockDispatchers(dispatcher), previewSurface).apply {
            attachInfo(app, ProviderInfo().apply { authority = "test.adb-input" })
        }
    }
}
