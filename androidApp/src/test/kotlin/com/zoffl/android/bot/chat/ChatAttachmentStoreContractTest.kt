package com.zoffl.android.bot.chat

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.spyk
import android.app.Application
import android.content.ContextWrapper
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
class ChatAttachmentStoreContractTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store(root: File): StoredChatImages = StoredChatImages(spyk(ContextWrapper(RuntimeEnvironment.getApplication())) {
        every { filesDir } returns File(root, "files")
        every { cacheDir } returns File(root, "cache")
    }, mockDispatchers(Dispatchers.IO))

    @Test
    fun invalidOrBlockedAttachmentDestinationsPreserveThePendingImage() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val pending = File(root, "pending.png").apply { writeText("selected image") }
        assertEquals("Invalid conversation ID.", store.save("../outside", pending, "png", "image/png").assertFailure())
        File(root, "files").writeText("blocked directory")
        assertEquals("Could not save the image.", store.save("current", pending, "png", "image/png").assertFailure())
        assertEquals("selected image", pending.readText())
    }

    @Test
    fun duplicateContentReusesTheSavedAttachmentWithoutReplacingIt() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val first = File(root, "first").apply { writeText("image content") }
        val saved = store.save("current", first, "png", "image/png").assertSuccess()
        val existing = store.resolveFile(saved).assertSuccess()
        assertTrue(existing.setLastModified(1000))
        val second = File(root, "second").apply { writeText("image content") }
        assertEquals(saved, store.save("current", second, "png", "image/png").assertSuccess())
        assertEquals(1000L, existing.lastModified())
        assertEquals("image content", existing.readText())
        assertEquals("image content", second.readText())
    }

    @Test
    fun aBlockedSavedFilenameDoesNotConsumeTheNextPendingImage() = runTest {
        val root = temporary.newFolder()
        val store = store(root)
        val original = File(root, "original").apply { writeText("image content") }
        val image = store.save("current", original, "png", "image/png").assertSuccess()
        val destination = store.resolveFile(image).assertSuccess()
        assertTrue(destination.delete())
        assertTrue(destination.mkdir())
        val pending = File(root, "pending").apply { writeText("image content") }
        assertEquals("Could not save the image.", store.save("current", pending, "png", "image/png").assertFailure())
        assertEquals("image content", pending.readText())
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
        assertTrue(store.save("current", File(root, "missing"), "png", "image/png").assertFailure().isNotBlank())
        assertTrue(File(root, "files").walkTopDown().none { it.isFile })
    }
}
