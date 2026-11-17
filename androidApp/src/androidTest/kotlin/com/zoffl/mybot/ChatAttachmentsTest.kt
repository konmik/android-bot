package com.zoffl.mybot

import com.zoffl.mybot.result.assertSuccess

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.ChatTestScreen as ChatScreen
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.zoffl.mybot.gateway.chat.ChatAttachmentStore
import android.net.Uri
import android.graphics.BitmapFactory

class ChatAttachmentsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun pickedImageCanBeSentWithoutTextAndRemainsVisibleAfterSending() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sessionId = UUID.randomUUID().toString()
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "attachment-test.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }))
        val bitmap = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        resolver.openOutputStream(uri).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, requireNotNull(it)) }
        bitmap.recycle()
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, cwd = "/projects/attachment-test"))
        val accepted = mutableStateOf(false)
        val sent = mutableListOf<Pair<String, List<ChatImage>>>()
        Intents.init()
        try {
            Intents.intending(hasAction(MediaStore.ACTION_PICK_IMAGES)).respondWith(
                Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)),
            )
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                ChatScreen(state.value, {}, attachmentSessionId = sessionId, onSendImages = { text, images ->
                    sent.add(text to images)
                    if (accepted.value) state.value = state.value.copy(messages = listOf(
                        ChatMessage(ChatRole.User, images.map { ChatContent.Image(it) }, id = "sent-image"),
                    ))
                    accepted.value
                })
            }
            val attach = compose.onNodeWithContentDescription("Attach image")
            val editorBounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            val attachBounds = attach.fetchSemanticsNode().boundsInRoot
            val sendBounds = compose.onNodeWithContentDescription("Send").fetchSemanticsNode().boundsInRoot
            assertTrue(attachBounds.top >= editorBounds.bottom)
            assertTrue(attachBounds.left < sendBounds.left)
            attach.performClick()
            compose.onNodeWithText("Take photo").assertIsDisplayed()
            compose.onNodeWithText("Pick image").performClick()
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithContentDescription("Attached image").fetchSemanticsNode() }.isSuccess
            }
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithContentDescription("Attached image").assertIsDisplayed()
            compose.onNodeWithContentDescription("Send").performClick()
            compose.onNodeWithContentDescription("Attached image").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals("", sent.single().first)
                assertEquals(1, sent.single().second.size)
                accepted.value = true
            }
            compose.onNodeWithContentDescription("Send").performClick()
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithContentDescription("Attached image").fetchSemanticsNode() }.isSuccess
            }
            compose.onNodeWithContentDescription("Attached image").assertIsDisplayed()
            compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals(sent[0], sent[1])
                assertTrue(ChatAttachmentStore(context).file(sent[1].second.single()).assertSuccess().isFile)
            }
        } finally {
            Intents.release()
            resolver.delete(uri, null, null)
            File(context.filesDir, "linux/data/sessions/$sessionId").deleteRecursively()
        }
    }

    @Test
    fun cameraPhotoUsesPersistentImageAndRemovesCaptureFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sessionId = UUID.randomUUID().toString()
        val before = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }.toSet()
        val sent = mutableListOf<ChatImage>()
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, cwd = "/projects/attachment-test"))
        Intents.init()
        try {
            Intents.intending(hasAction(MediaStore.ACTION_IMAGE_CAPTURE)).respondWithFunction { intent ->
                val output = requireNotNull(intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java))
                val bitmap = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
                context.contentResolver.openOutputStream(output).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, requireNotNull(it)) }
                bitmap.recycle()
                Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
            compose.setContent {
                ChatScreen(state.value, {}, attachmentSessionId = sessionId, onSendImages = { _, images ->
                    sent.addAll(images)
                    state.value = state.value.copy(phase = ChatPhase.Responding)
                    true
                })
            }
            compose.onNodeWithContentDescription("Attach image").performClick()
            compose.onNodeWithText("Take photo").performClick()
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithContentDescription("Attached image").fetchSemanticsNode() }.isSuccess
            }
            compose.onNodeWithContentDescription("Send").performClick()
            compose.runOnIdle {
                val file = ChatAttachmentStore(context).file(sent.single()).assertSuccess()
                assertTrue(file.isFile)
                val decoded = BitmapFactory.decodeFile(file.path)
                assertEquals(1536, decoded.width)
                assertEquals(768, decoded.height)
                decoded.recycle()
                assertEquals(before, context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }.toSet())
                state.value = state.value.copy(phase = ChatPhase.Ready, error = "The selected model does not support images.", rejectedPrompt = ChatPrompt("", sent.toList()))
            }
            compose.onNodeWithContentDescription("Attached image").assertIsDisplayed()
            compose.onNodeWithText("The selected model does not support images.").assertIsDisplayed()
        } finally {
            Intents.release()
            File(context.filesDir, "linux/data/sessions/$sessionId").deleteRecursively()
        }
    }

    @Test
    fun cancelledCameraKeepsComposerEmptyAndRemovesCaptureFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }.toSet()
        Intents.init()
        try {
            Intents.intending(hasAction(MediaStore.ACTION_IMAGE_CAPTURE)).respondWith(
                Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            )
            compose.setContent {
                ChatScreen(ChatState(phase = ChatPhase.Ready, cwd = "/projects/attachment-test"), {}, onSendImages = { _, _ -> true })
            }
            compose.onNodeWithContentDescription("Attach image").performClick()
            compose.onNodeWithText("Take photo").performClick()
            compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
            compose.runOnIdle {
                assertEquals(before, context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }.toSet())
            }
        } finally {
            Intents.release()
        }
    }
}
