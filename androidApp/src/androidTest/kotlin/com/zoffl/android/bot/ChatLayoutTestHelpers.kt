package com.zoffl.android.bot

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.CompletedAssistantMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

fun ChatMessage.completion(): CompletedAssistantMessage {
    val messageId = checkNotNull(id)
    return CompletedAssistantMessage("entry:$messageId:0", messageId)
}

fun ComposeContentTestRule.assertChatOpensWithoutMoving(latestMessage: String) {
    mainClock.autoAdvance = false
    try {
        onNodeWithText("Open chat").performClick()
        mainClock.advanceTimeByFrame()
        val latest = onNodeWithText(latestMessage).assertIsDisplayed().fetchSemanticsNode()
        val initialMessage = latest.boundsInRoot
        val initialEditor = onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val maximumGap = with(density) { 64.dp.toPx() }
        assertTrue("The latest message must be fully visible on the opening frame", initialMessage.height >= latest.size.height - 1f)
        assertTrue("The opening frame must place the latest message just above the composer. Message=$initialMessage Editor=$initialEditor", initialEditor.top - initialMessage.bottom in 0f..maximumGap)
        repeat(8) { frame ->
            mainClock.advanceTimeByFrame()
            val message = onNodeWithText(latestMessage).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val editor = onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("The latest message must not move after the opening frame $frame", initialMessage.top, message.top, 1f)
            assertEquals("The latest message bottom must not move after the opening frame $frame", initialMessage.bottom, message.bottom, 1f)
            assertEquals("The composer must not move after the opening frame $frame", initialEditor.top, editor.top, 1f)
            assertEquals("The composer bottom must not move after the opening frame $frame", initialEditor.bottom, editor.bottom, 1f)
        }
    } finally {
        mainClock.autoAdvance = true
    }
}

private fun ComposeContentTestRule.messageBubbleBounds(marker: String): Rect =
    onNodeWithText(marker, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().parent!!.boundsInRoot

fun ComposeContentTestRule.chatAreaBounds(): Rect {
    val header = onNodeWithContentDescription("Back").fetchSemanticsNode().layoutInfo
    val editor = onNode(hasSetTextAction()).fetchSemanticsNode().layoutInfo
    val headerParents = generateSequence(header) { it.parentInfo }.toList()
    val editorParents = generateSequence(editor) { it.parentInfo }.toList()
    val shared = headerParents.first { parent -> editorParents.any { it === parent } }
    val headerBounds = layoutBounds(headerParents.first { it.parentInfo === shared })
    val composerBounds = layoutBounds(editorParents.first { it.parentInfo === shared })
    return Rect(headerBounds.left, headerBounds.bottom, headerBounds.right, composerBounds.top)
}

private fun layoutBounds(layout: LayoutInfo): Rect =
    (layout.getModifierInfo().firstOrNull()?.coordinates ?: layout.coordinates).boundsInRoot()

fun ComposeContentTestRule.assertComposerActionGap() {
    val expected = with(density) { 8.dp.roundToPx().toFloat() }
    val gap = runOnIdle {
        val editor = onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val attach = onNodeWithContentDescription("Attach image").fetchSemanticsNode().layoutInfo
        val send = onNodeWithContentDescription("Send").fetchSemanticsNode().layoutInfo
        val sendParents = generateSequence(send) { it.parentInfo }.toList()
        val buttons = generateSequence(attach) { it.parentInfo }.first { parent -> sendParents.any { it === parent } }
        layoutBounds(buttons).top - editor.bottom
    }
    assertEquals("Gap between chat input and buttons", expected, gap, 1f)
}

fun ComposeContentTestRule.assertFirstMessageAtTop(marker: String) {
    val bubble = messageBubbleBounds(marker)
    val area = chatAreaBounds()
    val maximumGap = with(density) { 24.dp.toPx() }
    assertTrue("The first message must start at the top of the chat. Bubble=$bubble Area=$area",
        bubble.top - area.top in 0f..maximumGap)
}

fun ComposeContentTestRule.assertMessageBottomAtCenter(marker: String) {
    val bubble = messageBubbleBounds(marker)
    val area = chatAreaBounds()
    assertEquals("The sent bubble bottom must match the chat center. Bubble=$bubble Area=$area",
        area.center.y, bubble.bottom, 1f)
    assertTrue("The sent bubble must stay above the composer", bubble.bottom < area.bottom)
}

fun ComposeContentTestRule.tailAboveComposer(marker: String): Rect {
    val node = onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode()
    val tail = node.boundsInRoot
    val input = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)).fetchSemanticsNode().boundsInRoot
    val maximumGap = with(density) { 64.dp.toPx() }
    assertTrue("The reply tail must be fully visible above the composer. Tail=$tail Input=$input", tail.height >= node.size.height - 1f && input.top - tail.bottom in 0f..maximumGap)
    return tail
}
