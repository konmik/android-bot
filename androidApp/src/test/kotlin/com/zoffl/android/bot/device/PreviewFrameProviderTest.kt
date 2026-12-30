package com.zoffl.android.bot.device

import android.app.Application
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.hardware.HardwareBuffer
import android.net.Uri
import android.os.Bundle
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.PreviewFrameProvider
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PreviewFrameProviderTest {
    @Test
    fun rendersAndClosesHardwareBufferThroughGateway() {
        val gateway = mockk<PreviewSurfaceGateway>()
        val provider = provider(gateway)
        ShadowBinder.setCallingUid(2000)

        assertTrue(provider.onCreate())
        assertFalse(provider.call("preview-frame", null, Bundle()).getBoolean("rendered"))

        var closed = false
        val buffer = mockk<HardwareBuffer> {
            every { close() } answers { closed = true }
        }
        every { gateway.renderHardwareBuffer(buffer) } returns Result.Success(Unit)
        val extras = Bundle().apply { putParcelable("buffer", buffer) }
        assertTrue(provider.call("preview-frame", null, extras).getBoolean("rendered"))
        assertTrue(closed)
    }

    @Test
    fun preservesPrimaryFailureWhenBufferCloseAlsoThrows() {
        val gateway = mockk<PreviewSurfaceGateway>()
        val provider = provider(gateway)
        ShadowBinder.setCallingUid(2000)

        val primary = IllegalStateException("Render failed")
        val closeError = RuntimeException("Close failed")
        val buffer = mockk<HardwareBuffer> {
            every { close() } throws closeError
        }
        every { gateway.renderHardwareBuffer(buffer) } throws primary
        val extras = Bundle().apply { putParcelable("buffer", buffer) }

        val thrown = assertThrows(IllegalStateException::class.java) {
            provider.call("preview-frame", null, extras)
        }
        assertEquals(primary, thrown)
        assertEquals(listOf<Throwable>(closeError), thrown.suppressed.toList())
    }

    @Test
    fun rejectsOtherApplicationsAndUnsupportedOperations() {
        val provider = provider(PreviewSurfaceGateway())
        ShadowBinder.setCallingUid(12345)
        assertThrows(SecurityException::class.java) { provider.call("preview-frame", null, null) }

        ShadowBinder.setCallingUid(2000)
        assertTrue(provider.call("unknown", null, null).containsKey("error"))

        val uri = Uri.parse("content://test.preview-frame")
        assertNull(provider.getType(uri))
        assertThrows(UnsupportedOperationException::class.java) { provider.query(uri, null, null, null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.insert(uri, ContentValues()) }
        assertThrows(UnsupportedOperationException::class.java) { provider.update(uri, ContentValues(), null, null) }
        assertThrows(UnsupportedOperationException::class.java) { provider.delete(uri, null, null) }
    }

    private fun provider(gateway: PreviewSurfaceGateway): PreviewFrameProvider {
        val app = RuntimeEnvironment.getApplication()
        return PreviewFrameProvider(gateway, mockDispatchers(Dispatchers.Unconfined)).apply {
            attachInfo(app, ProviderInfo().apply { authority = "test.preview-frame" })
        }
    }
}
