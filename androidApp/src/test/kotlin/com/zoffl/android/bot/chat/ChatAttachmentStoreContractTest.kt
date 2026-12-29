package com.zoffl.android.bot.chat

import android.app.Application
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import android.util.Size
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class ChatAttachmentStoreContractTest {
    @get:Rule val temporary = TemporaryFolder()

    private val animatedGif: ByteArray = Base64.decode(
        "R0lGODlhAgACAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEAAAAh+QQACgAAACwAAAAAAgACAAAIBgABCAQQEAAh+QQBCgABACwAAAAAAgACAIEAAP8AAAAAAAAAAAAIBgABCAQQEAA7",
        Base64.DEFAULT,
    )

    @Before
    fun mockImageDecoder() {
        mockkStatic(ImageDecoder::class)
        every { ImageDecoder.createSource(any<File>()) } returns mockk()
        every { ImageDecoder.decodeBitmap(any(), any()) } answers {
            val listener = secondArg<ImageDecoder.OnHeaderDecodedListener>()
            val decoder = mockk<ImageDecoder>(relaxed = true)
            val info = mockk<ImageDecoder.ImageInfo> {
                every { mimeType } returns "image/gif"
                every { isAnimated } returns true
                every { size } returns Size(2, 2)
            }
            listener.onHeaderDecoded(decoder, info, firstArg())
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }
    }

    @After
    fun releaseImageDecoder() {
        unmockkStatic(ImageDecoder::class)
    }

    private fun store(root: File): StoredChatImages = StoredChatImages(spyk(ContextWrapper(RuntimeEnvironment.getApplication())) {
        every { filesDir } returns File(root, "files")
        every { cacheDir } returns File(root, "cache").apply { mkdirs() }
    }, mockDispatchers(Dispatchers.IO))

    @Test
    fun invalidOrBlockedAttachmentDestinationsPreserveThePendingImage() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val pending = File(root, "pending.gif").apply { writeBytes(animatedGif) }
        assertEquals("Invalid conversation ID.", store.import("../outside", Uri.fromFile(pending)).assertFailure())
        File(root, "files").writeText("blocked directory")
        assertEquals("Could not save the image.", store.import("current", Uri.fromFile(pending)).assertFailure())
        assertArrayEquals(animatedGif, pending.readBytes())
    }

    @Test
    fun duplicateContentReusesTheSavedAttachmentWithoutReplacingIt() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val first = File(root, "first.gif").apply { writeBytes(animatedGif) }
        val saved = store.import("current", Uri.fromFile(first)).assertSuccess()
        val existing = store.resolveFile(saved).assertSuccess()
        assertTrue(existing.setLastModified(1000))
        val second = File(root, "second.gif").apply { writeBytes(animatedGif) }
        assertEquals(saved, store.import("current", Uri.fromFile(second)).assertSuccess())
        assertEquals(1000L, existing.lastModified())
        assertArrayEquals(animatedGif, existing.readBytes())
        assertArrayEquals(animatedGif, second.readBytes())
    }

    @Test
    fun aBlockedSavedFilenameDoesNotConsumeTheNextPendingImage() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val original = File(root, "original.gif").apply { writeBytes(animatedGif) }
        val image = store.import("current", Uri.fromFile(original)).assertSuccess()
        val destination = store.resolveFile(image).assertSuccess()
        assertTrue(destination.delete())
        assertTrue(destination.mkdir())
        val pending = File(root, "pending.gif").apply { writeBytes(animatedGif) }
        assertEquals("Could not save the image.", store.import("current", Uri.fromFile(pending)).assertFailure())
        assertArrayEquals(animatedGif, pending.readBytes())
        assertTrue(destination.isDirectory)
    }

    @Test
    fun imagePathsStayWithinTheirOwnedDirectories() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val hash = "a".repeat(64)
        assertEquals(File(root, "cache/run-images/$hash"), store.resolveFile(ChatImage("/run-images/$hash", "image/png")).assertSuccess())
        for (path in listOf("/run-images/", "/run-images/" + "a".repeat(63), "/run-images/" + "A".repeat(64),
            "/run-images/../outside", "/outside.png", "/sessions/../../outside", "/sessions/..")) {
            assertEquals(path, "Invalid image path.", store.resolveFile(ChatImage(path, "image/png")).assertFailure())
        }
        assertEquals(File(root, "files/linux/data/sessions/current/attachments/image.png").canonicalFile,
            store.resolveFile(ChatImage("/sessions/current/attachments/image.png", "image/png")).assertSuccess())
    }

    @Test
    fun aRemovedPendingImageProducesNoSavedAttachment() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        assertTrue(store.import("current", Uri.fromFile(File(root, "missing"))).assertFailure().isNotBlank())
        assertTrue(File(root, "files").walkTopDown().none { it.isFile })
    }
}
