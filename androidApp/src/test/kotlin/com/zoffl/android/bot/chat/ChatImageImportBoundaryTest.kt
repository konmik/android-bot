package com.zoffl.android.bot.chat

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import com.zoffl.android.bot.result.assertFailure
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatImageImportBoundaryTest {
    private val resolver = mockk<ContentResolver> { every { openInputStream(any()) } returns null }
    private val app = spyk(RuntimeEnvironment.getApplication()) { every { contentResolver } returns resolver }

    @Test
    fun invalidConversationIdsCannotImportOrChangeTheSourceFile() = runTest {
        val source = File(app.cacheDir, "selected-image").apply { writeText("caller-owned bytes") }
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        try {
            val images = StoredChatImages(app, dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler)))
            images.import("../outside", Uri.fromFile(source)).assertFailure()
            assertEquals("caller-owned bytes", source.readText())
            assertEquals(existing, app.cacheDir.listFiles().orEmpty().toSet())
            assertTrue(File(app.filesDir, "linux/data/sessions").listFiles().isNullOrEmpty())
        } finally {
            source.delete()
        }
    }

    @Test
    fun anUnavailableContentStreamLeavesNoTemporaryOrSavedAttachment() = runTest {
        val uri = Uri.parse("content://images/unavailable")
        assertNull(app.contentResolver.openInputStream(uri))
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        val images = StoredChatImages(app, dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler)))
        assertTrue(images.import("current", uri).assertFailure().isNotBlank())
        assertEquals(existing, app.cacheDir.listFiles().orEmpty().toSet())
        assertTrue(File(app.filesDir, "linux/data/sessions/current/attachments").listFiles().isNullOrEmpty())
    }

}
