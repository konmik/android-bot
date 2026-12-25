package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.result.assertSuccess

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import android.net.Uri
import android.graphics.BitmapFactory
import com.zoffl.android.bot.stateful.chat.data

class ChatAttachmentsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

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
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(cwd = "/projects/attachment-test")))
        val accepted = mutableStateOf(false)
        val sent = mutableListOf<Pair<String, List<ChatImage>>>()
        var requestCode: Int? = null
        val owner = deferredActivityResults { code, _ -> requestCode = code }
        try {
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    ChatScreen(state.value, {}, attachmentSessionId = sessionId, onSendImages = { text, images ->
                        sent.add(text to images)
                        if (accepted.value) state.value = state.value.withData(state.value.data.copy(messages = listOf(
                            ChatMessage(ChatRole.User, images.map { ChatContent.Image(it) }, id = "sent-image"),
                        )))
                        accepted.value
                    })
                }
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
            restoration.emulateSavedInstanceStateRestore()
            compose.runOnIdle {
                assertTrue(owner.activityResultRegistry.dispatchResult(requireNotNull(requestCode), Activity.RESULT_OK, Intent().setData(uri)))
            }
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
                assertTrue(runBlocking { StoredChatImages(context, mockDispatchers(Dispatchers.IO)).resolveFile(sent[1].second.single()) }.assertSuccess().isFile)
            }
        } finally {
            resolver.delete(uri, null, null)
            File(context.filesDir, "linux/data/sessions/$sessionId").deleteRecursively()
        }
    }

    @Test
    fun cameraPhotoUsesPersistentImageAndRemovesCaptureFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sessionId = UUID.randomUUID().toString()
        val sent = mutableListOf<ChatImage>()
        val messages = listOf(ChatMessage(ChatRole.User, "Name a fruit."), ChatMessage(ChatRole.Assistant, "Apricot."))
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(cwd = "/projects/attachment-test", messages = messages)))
        val rejected = MutableSharedFlow<ChatPrompt>(extraBufferCapacity = 1)
        var requestCode: Int? = null
        var captureUri: Uri? = null
        var launchCount = 0
        val owner = deferredActivityResults { code, input ->
            requestCode = code
            captureUri = input as Uri
            launchCount++
        }
        var recreating = false
        val activity = mockk<Activity> { every { isChangingConfigurations } answers { recreating } }
        try {
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalActivity provides activity) {
                    ChatScreen(state.value, {}, attachmentSessionId = sessionId, onSendImages = { _, images ->
                        sent.addAll(images)
                        state.value = ChatState.Responding(state.value.data)
                        true
                    }, rejectedPrompts = rejected)
                }
            }
            val attach = compose.onNodeWithContentDescription("Attach image")
            attach.performClick()
            compose.onNodeWithText("Take photo").performClick()
            compose.runOnIdle {
                val output = requireNotNull(captureUri)
                val bitmap = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
                context.contentResolver.openOutputStream(output).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, requireNotNull(it)) }
                bitmap.recycle()
                recreating = true
            }
            restoration.emulateSavedInstanceStateRestore()
            attach.performClick()
            compose.onNodeWithText("Take photo").performClick()
            compose.runOnIdle {
                recreating = false
                assertEquals(1, launchCount)
                assertTrue(owner.activityResultRegistry.dispatchResult(requireNotNull(requestCode), Activity.RESULT_OK, null))
            }
            compose.waitUntil(10_000) {
                runCatching { compose.onNodeWithContentDescription("Attached image").fetchSemanticsNode() }.isSuccess
            }
            val reply = compose.onNodeWithText("Apricot.").assertIsDisplayed().fetchSemanticsNode()
            assertTrue("The reply must remain fully visible after attaching a photo", reply.boundsInRoot.height >= reply.size.height - 1f)
            compose.onNodeWithContentDescription("Send").performClick()
            compose.runOnIdle {
                val file = runBlocking { StoredChatImages(context, mockDispatchers(Dispatchers.IO)).resolveFile(sent.single()) }.assertSuccess()
                assertTrue(file.isFile)
                val decoded = BitmapFactory.decodeFile(file.path)
                assertEquals(1536, decoded.width)
                assertEquals(768, decoded.height)
                decoded.recycle()
                assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("camera-") })
                state.value = ChatState.Ready(state.value.data.copy(error = UiText.Literal("The selected model does not support images.")))
                rejected.tryEmit(ChatPrompt("", sent.toList()))
            }
            compose.onNodeWithContentDescription("Attached image").assertIsDisplayed()
            compose.onNodeWithText("The selected model does not support images.").assertIsDisplayed()
        } finally {
            recreating = false
            File(context.filesDir, "linux/data/sessions/$sessionId").deleteRecursively()
        }
    }

    @Test
    fun cancelledCameraKeepsComposerEmptyAndNextCaptureReplacesTempFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }.toSet()
        Intents.init()
        try {
            Intents.intending(hasAction(MediaStore.ACTION_IMAGE_CAPTURE)).respondWith(
                Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            )
            compose.setContent {
                ChatScreen(ChatState.Ready(ChatConversationData(cwd = "/projects/attachment-test")), {}, onSendImages = { _, _ -> true })
            }
            compose.onNodeWithContentDescription("Attach image").performClick()
            compose.onNodeWithText("Take photo").performClick()
            compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
            val firstCapture = compose.runOnIdle {
                context.cacheDir.listFiles().orEmpty().single { it.name.startsWith("camera-") && it !in before }
            }
            compose.onNodeWithContentDescription("Attach image").performClick()
            compose.onNodeWithText("Take photo").performClick()
            compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
            compose.runOnIdle {
                assertFalse(firstCapture.exists())
                assertEquals(1, context.cacheDir.listFiles().orEmpty().count { it.name.startsWith("camera-") && it !in before })
            }
        } finally {
            Intents.release()
            context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("camera-") }.forEach { it.delete() }
        }
    }

    @Test
    fun successfulClearIgnoresThePendingCameraCapture() {
        val clearSucceeds = mutableStateOf(false)
        var requestCode: Int? = null
        val owner = deferredActivityResults { code, _ -> requestCode = code }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                ChatScreen(ChatState.Ready(ChatConversationData(cwd = "/projects/attachment-test")), {}, onClear = { clearSucceeds.value })
            }
        }
        compose.onNodeWithContentDescription("Attach image").performClick()
        compose.onNodeWithText("Take photo").performClick()

        val clear = compose.onNodeWithContentDescription("Clear")
        clear.performClick()
        compose.runOnIdle { clearSucceeds.value = true }
        clear.performClick()
        compose.runOnIdle {
            assertTrue(owner.activityResultRegistry.dispatchResult(requireNotNull(requestCode), Activity.RESULT_OK, null))
        }
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
    }

    private fun deferredActivityResults(onLaunch: (Int, Any?) -> Unit): ActivityResultRegistryOwner {
        val registry = spyk(compose.activity.activityResultRegistry)
        every { registry.onLaunch(any(), any<ActivityResultContract<Any?, Any?>>(), any(), any()) } answers {
            onLaunch(firstArg(), thirdArg())
        }
        return mockk<ActivityResultRegistryOwner> { every { activityResultRegistry } returns registry }
    }
}
