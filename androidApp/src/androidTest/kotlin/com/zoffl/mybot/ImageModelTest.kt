package com.zoffl.mybot

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatImages
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ConversationSession
import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ImageModelTest {
    @Test
    fun modelReadsImageAndReopenedChatUsesTheSameFile() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveImages") == "true")
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val sessionId = UUID.randomUUID().toString()
        val source = File.createTempFile("vision-test-", ".png", application.cacheDir)
        val digits = Random.nextInt(100000, 1000000).toString()
        val bitmap = Bitmap.createBitmap(480, 160, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        Canvas(bitmap).drawText(digits, 20f, 115f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 100f
        })
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val images = ChatImages(application)
        var session: ConversationSession? = null
        try {
            val image = images.import(sessionId, Uri.fromFile(source))
            val opened = ConversationSession(application, sessionId = sessionId)
            session = opened
            val ready = withTimeout(120_000) { opened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(ready.error, ChatPhase.Ready, ready.phase)
            assertTrue(opened.send("Read the six digits in the attached image. Reply with only those digits. Do not use tools.", listOf(image)))
            val result = withTimeout(180_000) { opened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(result.error, ChatPhase.Ready, result.phase)
            assertTrue(result.error.orEmpty(), result.messages.any { it.role == ChatRole.Assistant && it.text.trim() == digits })
            assertEquals(image, result.messages.first { it.role == ChatRole.User }.content.filterIsInstance<ChatContent.Image>().single().image)
            opened.close()
            val reopened = ConversationSession(application, sessionId = sessionId)
            session = reopened
            val restored = withTimeout(120_000) { reopened.state.first { it.phase == ChatPhase.Ready || it.phase == ChatPhase.Failed } }
            assertEquals(restored.error, ChatPhase.Ready, restored.phase)
            assertEquals(image, restored.messages.first { it.role == ChatRole.User }.content.filterIsInstance<ChatContent.Image>().single().image)
            assertTrue(images.file(image).isFile)
        } finally {
            session?.close()
            source.delete()
        }
    }
}
