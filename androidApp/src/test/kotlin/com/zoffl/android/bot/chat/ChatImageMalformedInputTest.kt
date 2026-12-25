package com.zoffl.android.bot.chat

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import android.app.Application
import android.net.Uri
import com.zoffl.android.bot.result.assertFailure
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatImageMalformedInputTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun malformedImageHeadersLeaveTheSourceAndAttachmentDirectoryUnchanged() = runTest {
        val signature = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        fun chunk(length: Int, type: String, bytes: ByteArray = byteArrayOf()): ByteArray {
            val output = ByteArrayOutputStream()
            DataOutputStream(output).use { it.writeInt(length); it.write(type.toByteArray(Charsets.US_ASCII)); it.write(bytes) }
            return output.toByteArray()
        }
        val malformed = listOf(byteArrayOf(), byteArrayOf(1, 2, 3), signature,
            signature + chunk(-1, "IHDR"), signature + chunk(12, "IHDR"),
            signature + chunk(0, "IEND"), signature + chunk(0, "IDAT"))
        val images = StoredChatImages(app, dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler)))
        val source = File(app.cacheDir, "malformed-source")
        try {
            for (bytes in malformed) {
                source.writeBytes(bytes)
                val existing = app.cacheDir.listFiles().orEmpty().toSet()
                assertTrue(images.import("current", Uri.fromFile(source)).assertFailure().isNotBlank())
                assertArrayEquals(bytes, source.readBytes())
                assertEquals(existing, app.cacheDir.listFiles().orEmpty().toSet())
                assertTrue(File(app.filesDir, "linux/data/sessions/current/attachments").listFiles().isNullOrEmpty())
            }
        } finally { source.delete() }
    }

    @Test
    fun aRemovedSourceCannotCreateAnAttachment() = runTest {
        val source = File(app.cacheDir, "removed-source")
        assertTrue(!source.exists())
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        val images = StoredChatImages(app, dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler)))
        assertTrue(images.import("current", Uri.fromFile(source)).assertFailure().isNotBlank())
        assertEquals(existing, app.cacheDir.listFiles().orEmpty().toSet())
        assertTrue(File(app.filesDir, "linux/data/sessions/current/attachments").listFiles().isNullOrEmpty())
    }

    @Test
    fun anInterruptedContentReadClosesTheStreamAndRemovesThePartialFile() = runTest {
        var closed = false
        val uri = Uri.parse("content://images/interrupted")
        val input = mockk<InputStream> {
                every { read() } answers { throw IOException() }
                every { read(any<ByteArray>()) } answers { throw IOException() }
                every { read(any<ByteArray>(), any(), any()) } answers { throw IOException() }
                every { close() } answers { closed = true }
            }
        shadowOf(app.contentResolver).registerInputStream(uri, input)
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        val images = StoredChatImages(app, dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler)))
        assertEquals("Could not import the image.", images.import("current", uri).assertFailure())
        assertTrue(closed)
        assertEquals(existing, app.cacheDir.listFiles().orEmpty().toSet())
        assertTrue(File(app.filesDir, "linux/data/sessions/current/attachments").listFiles().isNullOrEmpty())
    }
}
