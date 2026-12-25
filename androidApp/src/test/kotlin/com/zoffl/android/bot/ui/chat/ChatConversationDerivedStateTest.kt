package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.CompletedAssistantMessage
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatConversationDerivedStateTest {
    private val sampleImage = ChatImage(path = "/tmp/sample.png", mimeType = "image/png")

    @Test
    fun buildsChronologicalRowsAndFindsNewestUserTurnAcrossRowTypes() {
        val userMessage = ChatTimelineItem("message:u1:0", ChatTimelineRow.Message(ChatRole.User, "hi"))
        val assistantTools = ChatTimelineItem("message:a1:0", ChatTimelineRow.Tools(ToolTimelineState(emptyList())))
        val assistantMessage = ChatTimelineItem("message:a1:1", ChatTimelineRow.Message(ChatRole.Assistant, "hello"))
        val userImage = ChatTimelineItem("message:u2:0", ChatTimelineRow.Image(ChatRole.User, sampleImage))
        val assistantImage = ChatTimelineItem("message:a2:0", ChatTimelineRow.Image(ChatRole.Assistant, sampleImage))
        val turns = listOf(
            ChatTurn("message:u1:0", listOf(userMessage, assistantTools, assistantMessage)),
            ChatTurn("message:u2:0", listOf(userImage, assistantImage)),
            ChatTurn("message:a1:0", listOf(assistantTools)),
        )

        val rows = buildChronologicalRows(turns)
        assertEquals(6, rows.size)
        assertFalse(rows[0].isLastInTurn)
        assertTrue(rows[2].isLastInTurn)
        assertEquals("message:u1:0", firstRowKey(rows))
        assertEquals("message:a1:0", lastRowKey(rows))
        assertNull(firstRowKey(emptyList()))
        assertNull(lastRowKey(emptyList()))
        assertEquals("message:u2:0", findNewestUserTurnKey(turns))
        assertEquals("message:u1:0", findNewestUserTurnKey(listOf(turns.first(), turns.last())))
        assertNull(findNewestUserTurnKey(listOf(turns.last())))
        assertEquals(rows.asReversed(), orderDisplayedRows(rows, useReverseHistoryLayout = true))
        assertEquals(rows, orderDisplayedRows(rows, useReverseHistoryLayout = false))
    }

    @Test
    fun detectsNewSubmittedTurnsAndCompletedReplies() {
        val userMessage = ChatTimelineItem("message:u1:text:0", ChatTimelineRow.Message(ChatRole.User, "hi"))
        val assistantTools = ChatTimelineItem("message:a1:tools:0", ChatTimelineRow.Tools(ToolTimelineState(emptyList())))
        val assistantText = ChatTimelineItem("message:a1:text:1", ChatTimelineRow.Message(ChatRole.Assistant, "done"))
        val assistantImage = ChatTimelineItem("message:a1:image:2", ChatTimelineRow.Image(ChatRole.Assistant, sampleImage))
        val userImage = ChatTimelineItem("message:u2:image:0", ChatTimelineRow.Image(ChatRole.User, sampleImage))
        val turn = ChatTurn("message:u1:text:0", listOf(userMessage, assistantTools, assistantText, assistantImage))
        val secondTurn = ChatTurn("message:u2:image:0", listOf(userImage))
        val rows = buildChronologicalRows(listOf(turn, secondTurn))

        assertFalse(detectNewSubmittedTurn(rows, "message:a1:image:2", null, "message:u1:text:0", awaitingSubmittedTurn = true))
        assertFalse(detectNewSubmittedTurn(rows, "message:a1:image:2", "message:u1:text:0", "message:u1:text:0", awaitingSubmittedTurn = true))
        assertTrue(detectNewSubmittedTurn(rows, "message:a1:image:2", "message:u2:image:0", "message:u1:text:0", awaitingSubmittedTurn = true))
        assertTrue(detectNewSubmittedTurn(rows, "message:a1:image:2", "message:u2:image:0", "message:u1:text:0", awaitingSubmittedTurn = false))
        assertFalse(detectNewSubmittedTurn(rows, "missing", "message:u2:image:0", "message:u1:text:0", awaitingSubmittedTurn = false))
        assertFalse(detectNewSubmittedTurn(rows, "message:u2:image:0", "message:u2:image:0", "message:u1:text:0", awaitingSubmittedTurn = false))

        assertEquals("message:u2:image:0", resolveReservedTurnKey("message:u2:image:0", hasNewSubmittedTurn = true, reserveLatestTurn = false))
        assertEquals("message:u2:image:0", resolveReservedTurnKey("message:u2:image:0", hasNewSubmittedTurn = false, reserveLatestTurn = true))
        assertNull(resolveReservedTurnKey("message:u2:image:0", hasNewSubmittedTurn = false, reserveLatestTurn = false))
        assertEquals(listOf(userImage), findReservedTurnRows(listOf(turn, secondTurn), "message:u2:image:0"))
        assertEquals(emptyList<ChatTimelineItem>(), findReservedTurnRows(listOf(turn, secondTurn), null))
        assertEquals(emptyList<ChatTimelineItem>(), findReservedTurnRows(listOf(turn, secondTurn), "missing"))

        val history = ChatHistoryState(completedAssistantMessage = CompletedAssistantMessage("d1", "a1"))
        assertEquals("a1", completedMessageIdOf(history))
        assertEquals("d1", completedDurableIdOf(history))
        assertNull(completedMessageIdOf(ChatHistoryState()))
        assertNull(completedDurableIdOf(ChatHistoryState()))
        assertFalse(isNewestCompletedReply(null, rows))
        assertFalse(isNewestCompletedReply("a1", emptyList()))
        assertFalse(isNewestCompletedReply("a1", rows))
        assertTrue(isNewestCompletedReply("u2", rows))

        assertNull(findCompletedReply(null, turn))
        assertNull(findCompletedReply("a1", null))
        assertNull(findCompletedReply("u1", turn))
        val reply = findCompletedReply("a1", turn)
        assertEquals(CompletedReply("message:u1:text:0", listOf(assistantText, assistantImage)), reply)
        assertEquals(setOf("message:a1:text:1", "message:a1:image:2"), replyRowKeySet(reply))
        assertEquals(emptySet<String>(), replyRowKeySet(null))
        assertEquals(setOf("message:u2:image:0"), turnRowKeySet(secondTurn))
        assertEquals(emptySet<String>(), turnRowKeySet(null))
    }

    @Test
    fun evaluatesMeasurementReadinessAndViewportMetrics() {
        val assistantMessage = ChatTimelineRow.Message(ChatRole.Assistant, "answer")
        val assistantItem = ChatTimelineItem("message:a1:text:0", assistantMessage)
        val userItem = ChatTimelineItem("message:u1:text:0", ChatTimelineRow.Message(ChatRole.User, "question"))
        val toolsItem = ChatTimelineItem("message:t1:tools:0", ChatTimelineRow.Tools(ToolTimelineState(emptyList())))
        val rows = buildChronologicalRows(listOf(ChatTurn("message:u1:text:0", listOf(userItem, toolsItem, assistantItem))))

        assertEquals(assistantMessage, findNewestAssistantMessage(rows))
        assertNull(findNewestAssistantMessage(listOf(rows.first())))
        assertNull(findNewestAssistantMessage(emptyList()))
        assertTrue(isNewestAssistantMeasured(null, null, emptyMap()))
        assertFalse(isNewestAssistantMeasured(assistantMessage, assistantItem.key, emptyMap()))
        assertTrue(isNewestAssistantMeasured(assistantMessage, assistantItem.key, mapOf(assistantItem.key to ("answer" to 40))))

        val visible0 = mockk<LazyListItemInfo> { every { index } returns 0 }
        val visible1 = mockk<LazyListItemInfo> { every { index } returns 1 }
        val visible2 = mockk<LazyListItemInfo> { every { index } returns 2 }
        val visibleOutOfBounds = mockk<LazyListItemInfo> { every { index } returns 9 }
        val emptyLayout = mockk<LazyListLayoutInfo> {
            every { visibleItemsInfo } returns emptyList()
            every { viewportSize } returns IntSize(100, 200)
        }
        val populatedLayout = mockk<LazyListLayoutInfo> {
            every { visibleItemsInfo } returns listOf(visible0, visible1, visible2, visibleOutOfBounds)
            every { viewportSize } returns IntSize(100, 200)
        }
        assertEquals(IntSize(100, 200), layoutViewportSize(emptyLayout))
        assertNull(layoutViewportSize(null))
        assertFalse(areInitialRowMeasurementsReady(null, rows, emptyMap()))
        assertFalse(areInitialRowMeasurementsReady(emptyLayout, rows, emptyMap()))
        assertFalse(areInitialRowMeasurementsReady(populatedLayout, rows, emptyMap()))
        assertTrue(areInitialRowMeasurementsReady(populatedLayout, rows, mapOf(assistantItem.key to ("answer" to 40))))
        assertTrue(shouldSwitchFromInitialLayout(initialLayoutSettled = true, initialRowMeasurementsReady = true))
        assertFalse(shouldSwitchFromInitialLayout(initialLayoutSettled = false, initialRowMeasurementsReady = true))
        assertTrue(shouldUseReverseHistoryLayout(positioningInitialHistory = true, hasNewSubmittedTurn = false))
        assertFalse(shouldUseReverseHistoryLayout(positioningInitialHistory = true, hasNewSubmittedTurn = true))

        val messagesContent = ChatContentState.Messages(ChatTimelineState(turns = listOf(ChatTurn("message:u1:0", listOf(userItem)))))
        val history = ChatHistoryState(
            isStarting = true,
            hasOlderMessages = true,
            content = messagesContent,
        )
        assertEquals(ChatBodyStage.Loading, resolveChatBodyStage(ChatContentState.Loading, false))
        assertEquals(ChatBodyStage.Loading, resolveChatBodyStage(ChatContentState.Failed, false))
        assertEquals(ChatBodyStage.Messages, resolveChatBodyStage(messagesContent, false))
        assertEquals(ChatBodyStage.Empty, resolveChatBodyStage(ChatContentState.Empty.General, false))
        assertEquals(ChatBodyStage.Empty, resolveChatBodyStage(ChatContentState.Empty.Bot("/projects/a", null), false))
        assertEquals(ChatBodyStage.Loading, resolveChatBodyStage(ChatContentState.Empty.Bot("/projects/a", "# Hi"), false))
        assertEquals(ChatBodyStage.Empty, resolveChatBodyStage(ChatContentState.Empty.Bot("/projects/a", "# Hi"), true))
        assertTrue(shouldShowChatLoadingPill(ChatContentState.Loading, bodyStage = ChatBodyStage.Loading))
        assertFalse(shouldShowChatLoadingPill(ChatContentState.Empty.General, bodyStage = ChatBodyStage.Empty))
        assertFalse(shouldShowChatLoadingPill(messagesContent, bodyStage = ChatBodyStage.Messages))
        assertFalse(shouldShowChatLoadingPill(ChatContentState.Failed, bodyStage = ChatBodyStage.Loading))

        val metrics = computeChatViewportMetrics(
            maxHeight = 600.dp,
            barPadding = PaddingValues(top = 56.dp, bottom = 72.dp),
            density = Density(1f),
            previousBottomClearance = 80.dp,
            awaitingSubmittedTurn = true,
            hasNewSubmittedTurn = false,
            hasError = false,
            submittedPlacement = SubmittedTurnPlacement("message:u1:0", 1, false, 300),
            reservedTurnKey = "message:u1:0",
            reservedTurnRows = listOf(userItem, assistantItem),
            reservedRowHeights = mapOf(userItem.key to 100),
            history = history,
            useReverseHistoryLayout = false,
            chronologicalRowCount = 2,
        )
        assertTrue(metrics.preserveComposerClearance)
        assertEquals(80.dp, metrics.bottomClearance)
        assertTrue(metrics.showReservedSpacer)
        assertEquals(4, metrics.expectedItemCount)

        val firstTurnMetrics = computeChatViewportMetrics(
            maxHeight = 600.dp,
            barPadding = PaddingValues(top = 56.dp, bottom = 72.dp),
            density = Density(1f),
            previousBottomClearance = null,
            awaitingSubmittedTurn = true,
            hasNewSubmittedTurn = false,
            hasError = false,
            submittedPlacement = null,
            reservedTurnKey = "message:u1:0",
            reservedTurnRows = listOf(userItem),
            reservedRowHeights = mapOf(userItem.key to 600),
            history = history.copy(hasOlderMessages = false),
            useReverseHistoryLayout = true,
            chronologicalRowCount = 1,
        )
        assertEquals(88.dp, firstTurnMetrics.bottomClearance)
        assertFalse(firstTurnMetrics.showReservedSpacer)
        assertEquals(1, firstTurnMetrics.expectedItemCount)
    }
}
