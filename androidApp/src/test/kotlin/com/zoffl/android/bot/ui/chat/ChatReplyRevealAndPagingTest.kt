package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.node.Ref
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.util.UiText
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatReplyRevealAndPagingTest {
    private val sampleImage = ChatImage(path = "/tmp/reply.png", mimeType = "image/png")

    private fun listItem(key: Any, offset: Int, size: Int): LazyListItemInfo = mockk {
        every { this@mockk.key } returns key
        every { this@mockk.offset } returns offset
        every { this@mockk.size } returns size
    }

    private fun listStateWith(
        items: List<LazyListItemInfo>,
        totalItemsCount: Int = items.size,
        reverseLayout: Boolean = false,
        scrolling: Boolean = false,
        viewportStart: Int = 0,
        viewportEnd: Int = 500,
    ): LazyListState {
        val layout = mockk<LazyListLayoutInfo> {
            every { visibleItemsInfo } returns items
            every { this@mockk.totalItemsCount } returns totalItemsCount
            every { this@mockk.reverseLayout } returns reverseLayout
            every { viewportStartOffset } returns viewportStart
            every { viewportEndOffset } returns viewportEnd
        }
        return mockk {
            every { isScrollInProgress } returns scrolling
            every { layoutInfo } returns layout
        }
    }

    @Test
    fun blocksAndComputesHiddenReplyRevealScrolls() {
        val textItem = ChatTimelineItem("message:a1:text:0", ChatTimelineRow.Message(ChatRole.Assistant, "done"))
        val reply = CompletedReply("message:u1:text:0", listOf(textItem))
        val anchor = HistoryViewportAnchor("message:u1:text:0", 0, "message:u1:text:0", 1, null)
        val submission = SubmittedTurnPlacement("message:u1:text:0", 0, true, 40)
        val followingRef = Ref<ChatScrollState>()
        val notFollowingRef = Ref<ChatScrollState>().apply { value = ChatScrollState(followingReplies = false) }
        val turnItem = listItem("message:u1:text:0", 0, 50)
        val otherItem = listItem("message:old:text:0", 0, 50)

        assertNull(activeReplyToReveal(reply, loadingHistory = true))
        assertEquals(reply, activeReplyToReveal(reply, loadingHistory = false))

        assertNull(
            computeReplyRevealScroll(
                reply, anchor, listStateWith(listOf(turnItem)), null, null, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertNull(
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(turnItem), scrolling = true), null, null, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertNull(
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(turnItem)), submission, null, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertNull(
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(turnItem), reverseLayout = true), submission, submission to 100, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertNull(
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(turnItem), totalItemsCount = 2), null, null, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertEquals(
            0,
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(turnItem)), null, null, 100, 1,
                notFollowingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertEquals(
            0,
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(otherItem)), null, null, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
        assertEquals(
            Int.MAX_VALUE,
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(turnItem)), null, null, 100, 1,
                followingRef, setOf(textItem.key), setOf("message:u1:text:0"), emptyMap(), 0, 0,
            ),
        )
    }

    @Test
    fun computesVisibleReplyRevealOffsetsAcrossContentAndPositions() {
        val textItem = ChatTimelineItem("message:a1:text:0", ChatTimelineRow.Message(ChatRole.Assistant, "done"))
        val imageItem = ChatTimelineItem("message:a1:image:1", ChatTimelineRow.Image(ChatRole.Assistant, sampleImage))
        val toolsItem = ChatTimelineItem("message:a1:tools:2", ChatTimelineRow.Tools(ToolTimelineState(emptyList())))
        val reply = CompletedReply("message:u1:text:0", listOf(textItem, imageItem, toolsItem))
        val keys = setOf(textItem.key, imageItem.key, toolsItem.key, "extra-key")
        val settled = mapOf(textItem.key to "done", imageItem.key to sampleImage.path)
        val followingRef = Ref<ChatScrollState>().apply { value = ChatScrollState(followingReplies = true) }
        val notFollowingRef = Ref<ChatScrollState>().apply { value = ChatScrollState(followingReplies = false) }

        assertNull(
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(listItem(textItem.key, 50, 40))), null, null, 100, 1,
                followingRef, keys, keys, emptyMap(), 20, 20,
            ),
        )
        assertEquals(
            0,
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(listItem(textItem.key, -80, 50)), viewportStart = 0, viewportEnd = 500),
                null, null, 100, 1, notFollowingRef, keys, keys, settled, 20, 20,
            ),
        )
        assertEquals(
            0,
            computeReplyRevealScroll(
                reply, null, listStateWith(listOf(listItem(textItem.key, 490, 50)), viewportStart = 0, viewportEnd = 500),
                null, null, 100, 1, notFollowingRef, keys, keys, settled, 20, 20,
            ),
        )
        assertEquals(
            Int.MAX_VALUE,
            computeReplyRevealScroll(
                reply, null,
                listStateWith(listOf(listItem(textItem.key, 100, 40), listItem(imageItem.key, 140, 40), listItem("extra-key", 180, 20))),
                null, null, 100, 3, followingRef, keys, keys, settled, 20, 20,
            ),
        )
        assertEquals(
            0,
            computeReplyRevealScroll(
                reply, null,
                listStateWith(listOf(listItem(textItem.key, 100, 40), listItem(imageItem.key, 140, 40), listItem(toolsItem.key, 180, 40))),
                null, null, 100, 3, followingRef, keys, keys, settled, 20, 20,
            ),
        )
        assertEquals(
            -15,
            computeReplyRevealScroll(
                reply, null,
                listStateWith(listOf(listItem(textItem.key, 5, 40), listItem(toolsItem.key, 45, 40))),
                null, null, 100, 2, followingRef, keys, keys, settled, 20, 20,
            ),
        )
        assertEquals(
            30,
            computeReplyRevealScroll(
                reply, null,
                listStateWith(listOf(listItem(textItem.key, 400, 40), listItem(toolsItem.key, 440, 70))),
                null, null, 100, 2, followingRef, keys, keys, settled, 20, 20,
            ),
        )
        assertEquals(
            120,
            computeReplyRevealScroll(
                reply, null,
                listStateWith(listOf(listItem(textItem.key, 10, 300), listItem(toolsItem.key, 310, 290))),
                null, null, 100, 2, followingRef, keys, keys, settled, 20, 20,
            ),
        )
    }

    @Test
    fun reconcilesHistoryAnchorAcrossPagingStates() = runTest {
        val row0 = ChatTimelineItem("message:u1:text:0", ChatTimelineRow.Message(ChatRole.User, "old"))
        val row1 = ChatTimelineItem("message:u2:text:0", ChatTimelineRow.Message(ChatRole.User, "new"))
        val rows = buildChronologicalRows(listOf(ChatTurn(row0.key, listOf(row0)), ChatTurn(row1.key, listOf(row1))))
        val anchor = HistoryViewportAnchor(row1.key, 12, row1.key, previousPageRevision = 2, previousHistoryError = null)

        var cleared = false
        val keepList = listStateWith(emptyList(), totalItemsCount = 3)
        reconcileHistoryAnchor(null, ChatHistoryState(), row1.key, rows, keepList, 3) { cleared = true }
        assertEquals(false, cleared)

        reconcileHistoryAnchor(anchor, ChatHistoryState(loadingHistory = true), row0.key, rows, keepList, 3) { cleared = true }
        assertEquals(false, cleared)

        reconcileHistoryAnchor(anchor, ChatHistoryState(hasOlderMessages = true, pageRevision = 2, historyError = null), row1.key, rows, keepList, 3) { cleared = true }
        assertEquals(false, cleared)

        reconcileHistoryAnchor(
            anchor.copy(previousHistoryError = UiText.Literal("failed")),
            ChatHistoryState(hasOlderMessages = true, pageRevision = 2, historyError = UiText.Literal("failed")),
            row1.key,
            rows,
            keepList,
            3,
        ) { cleared = true }
        assertEquals(false, cleared)

        reconcileHistoryAnchor(anchor.copy(visibleItemKey = "missing"), ChatHistoryState(hasOlderMessages = false), row1.key, rows, keepList, 2) { cleared = true }
        assertEquals(true, cleared)

        cleared = false
        reconcileHistoryAnchor(anchor, ChatHistoryState(hasOlderMessages = true, pageRevision = 2, historyError = UiText.Literal("failed")), row1.key, rows, keepList, 3) { cleared = true }
        assertEquals(true, cleared)

        cleared = false
        reconcileHistoryAnchor(anchor, ChatHistoryState(hasOlderMessages = true, pageRevision = 3, historyError = null), row1.key, rows, keepList, 3) { cleared = true }
        assertEquals(true, cleared)

        cleared = false
        val scrollList = mockk<LazyListState>(relaxed = true) {
            every { layoutInfo } returns listStateWith(emptyList(), totalItemsCount = 3).layoutInfo
        }
        reconcileHistoryAnchor(anchor, ChatHistoryState(hasOlderMessages = true, pageRevision = 3), row0.key, rows, scrollList, 3) { cleared = true }
        assertEquals(true, cleared)
        coVerify(exactly = 1) { scrollList.scrollToItem(2, -12) }

        cleared = false
        val scrollNoHeader = mockk<LazyListState>(relaxed = true) {
            every { layoutInfo } returns listStateWith(emptyList(), totalItemsCount = 2).layoutInfo
        }
        reconcileHistoryAnchor(anchor, ChatHistoryState(hasOlderMessages = false, pageRevision = 2), row1.key, rows, scrollNoHeader, 2) { cleared = true }
        assertEquals(true, cleared)
        coVerify(exactly = 1) { scrollNoHeader.scrollToItem(1, -12) }
    }
}
