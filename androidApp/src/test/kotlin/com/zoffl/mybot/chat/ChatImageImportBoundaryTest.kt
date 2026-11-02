package com.zoffl.mybot.chat

import com.zoffl.mybot.gateway.chat.StoredChatImages
import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import com.zoffl.mybot.util.assertFailure
import java.io.File
import java.io.InputStream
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = Application::class,
    shadows = [ChatImageImportBoundaryTest.UnavailableResolver::class])
@OptIn(ExperimentalCoroutinesApi::class)
class ChatImageImportBoundaryTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun invalidConversationIdsCannotImportOrChangeTheSourceFile() = runTest {
        val source = File(app.cacheDir, "selected-image").apply { writeText("caller-owned bytes") }
        val existing = app.cacheDir.listFiles().orEmpty().toSet()
        try {
            val images = StoredChatImages(app, ioDispatcher = StandardTestDispatcher(testScheduler))
            images.import("../outside", Uri.fromFile(source)).assertFailure()
            images.importFile("../outside", source).assertFailure()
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
        val images = StoredChatImages(app, ioDispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(images.import("current", uri).assertFailure().isNotBlank())
        assertEquals(existing, app.cacheDir.listFiles().orEmpty().toSet())
        assertTrue(File(app.filesDir, "linux/data/sessions/current/attachments").listFiles().isNullOrEmpty())
    }

    @Implements(ContentResolver::class)
    class UnavailableResolver : ShadowContentResolver() {
        @Implementation
        override fun openInputStream(uri: Uri): InputStream? = null
    }
}
