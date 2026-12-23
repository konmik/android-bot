package com.zoffl.mybot.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.model.State
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.ui.components.LoadingPill
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.util.UiText

private data class RetainedEmptyContent(val content: ChatContentState.Empty, val parsedInstructions: State?)

private enum class ChatRowContentType {
    UserMessage,
    AssistantMessage,
    UserImage,
    AssistantImage,
    Tools,
    HistoryStatus,
    ReservedSpacer,
}

private fun ChatTimelineRow.contentType(): ChatRowContentType = when (this) {
    is ChatTimelineRow.Message -> if (role == ChatRole.User) ChatRowContentType.UserMessage else ChatRowContentType.AssistantMessage
    is ChatTimelineRow.Image -> if (role == ChatRole.User) ChatRowContentType.UserImage else ChatRowContentType.AssistantImage
    is ChatTimelineRow.Tools -> ChatRowContentType.Tools
}

@Composable
fun ChatHistoryList(
    history: ChatHistoryState,
    opening: Boolean,
    bodyStage: ChatBodyStage,
    parsedInstructions: State?,
    displayedRows: List<ChatListRow>,
    historyListState: LazyListState,
    useReverseHistoryLayout: Boolean,
    barPadding: PaddingValues,
    topClearance: Dp,
    bottomClearance: Dp,
    extraHistoryTopPadding: Dp,
    preserveComposerClearance: Boolean,
    reservedRowKeys: Set<String>,
    submittedPlacement: SubmittedTurnPlacement?,
    newestRowKey: String?,
    revealRowKeys: Set<String>,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    settledReplyRows: MutableMap<String, String>,
    showReservedSpacer: Boolean,
    reservedSpacerHeight: Dp,
    onRecordReservedRowHeight: (String, Int) -> Unit,
    onUpdateSubmissionBubbleHeight: (String, Int) -> Unit,
) {
    var retainedEmptyContent by remember(history.cwd) { mutableStateOf<RetainedEmptyContent?>(null) }
    var retainedRows by remember(history.cwd) { mutableStateOf(displayedRows) }
    if (bodyStage == ChatBodyStage.Empty) {
        (history.content as? ChatContentState.Empty)?.let { retainedEmptyContent = RetainedEmptyContent(it, parsedInstructions) }
    }
    if (displayedRows.isNotEmpty()) retainedRows = displayedRows

    AnimatedContent(
        targetState = bodyStage,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            fadeIn(tween(durationMillis = 180, easing = FastOutSlowInEasing)) togetherWith
                fadeOut(tween(durationMillis = 120, easing = FastOutLinearInEasing))
        },
        label = "chat-body-stage",
    ) { stage ->
        when (stage) {
            ChatBodyStage.Loading -> Box(Modifier.fillMaxSize())
            ChatBodyStage.Empty -> retainedEmptyContent?.let { empty ->
                EmptyChatContent(
                    state = empty.content,
                    parsedInstructions = empty.parsedInstructions,
                    modifier = Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance),
                )
            }
            ChatBodyStage.Messages -> ChatHistoryLazyColumn(
                history = history,
                opening = opening,
                displayedRows = displayedRows.ifEmpty { retainedRows },
                historyListState = historyListState,
                useReverseHistoryLayout = useReverseHistoryLayout,
                barPadding = barPadding,
                bottomClearance = bottomClearance,
                extraHistoryTopPadding = extraHistoryTopPadding,
                preserveComposerClearance = preserveComposerClearance,
                reservedRowKeys = reservedRowKeys,
                submittedPlacement = submittedPlacement,
                newestRowKey = newestRowKey,
                revealRowKeys = revealRowKeys,
                parsedMessages = parsedMessages,
                newestMarkdownState = newestMarkdownState,
                measuredMessages = measuredMessages,
                settledReplyRows = settledReplyRows,
                showReservedSpacer = showReservedSpacer,
                reservedSpacerHeight = reservedSpacerHeight,
                onRecordReservedRowHeight = onRecordReservedRowHeight,
                onUpdateSubmissionBubbleHeight = onUpdateSubmissionBubbleHeight,
            )
        }
    }
}

@Composable
private fun ChatHistoryLazyColumn(
    history: ChatHistoryState,
    opening: Boolean,
    displayedRows: List<ChatListRow>,
    historyListState: LazyListState,
    useReverseHistoryLayout: Boolean,
    barPadding: PaddingValues,
    bottomClearance: Dp,
    extraHistoryTopPadding: Dp,
    preserveComposerClearance: Boolean,
    reservedRowKeys: Set<String>,
    submittedPlacement: SubmittedTurnPlacement?,
    newestRowKey: String?,
    revealRowKeys: Set<String>,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    settledReplyRows: MutableMap<String, String>,
    showReservedSpacer: Boolean,
    reservedSpacerHeight: Dp,
    onRecordReservedRowHeight: (String, Int) -> Unit,
    onUpdateSubmissionBubbleHeight: (String, Int) -> Unit,
) {
    val overrideBottom = if (preserveComposerClearance) bottomClearance else null
    val listContentPadding = remember(barPadding, extraHistoryTopPadding, overrideBottom) {
        object : PaddingValues by PaddingValues(horizontal = 16.dp) {
            override fun calculateTopPadding() = barPadding.calculateTopPadding() + 16.dp + extraHistoryTopPadding

            override fun calculateBottomPadding() =
                overrideBottom ?: (barPadding.calculateBottomPadding() + 16.dp)
        }
    }
    val alignment = if (useReverseHistoryLayout) Alignment.Bottom else Alignment.Top
    val showTopHistoryStatus = history.hasOlderMessages && !useReverseHistoryLayout
    val showBottomHistoryStatus = history.hasOlderMessages && useReverseHistoryLayout
    val historyLoading = !opening && history.loadingHistory
    ChatMarkdownScope { messageTextStyle, markdownComponents ->
        LazyColumn(
            state = historyListState,
            reverseLayout = useReverseHistoryLayout,
            modifier = Modifier.fillMaxSize(),
            contentPadding = listContentPadding,
            verticalArrangement = Arrangement.spacedBy(16.dp, alignment),
        ) {
            if (showTopHistoryStatus) {
                item(key = "history-loading", contentType = ChatRowContentType.HistoryStatus) {
                    HistoryStatus(loading = historyLoading, error = history.historyError)
                }
            }
            items(
                items = displayedRows,
                key = { it.item.key },
                contentType = { it.item.row.contentType() },
            ) { entry ->
                ChatTimelineEntryRow(
                    entry = entry,
                    reservedRowKeys = reservedRowKeys,
                    submittedPlacement = submittedPlacement,
                    useReverseHistoryLayout = useReverseHistoryLayout,
                    newestRowKey = newestRowKey,
                    revealRowKeys = revealRowKeys,
                    messageTextStyle = messageTextStyle,
                    parsedMessages = parsedMessages,
                    newestMarkdownState = newestMarkdownState,
                    markdownComponents = markdownComponents,
                    measuredMessages = measuredMessages,
                    settledReplyRows = settledReplyRows,
                    onRecordReservedRowHeight = onRecordReservedRowHeight,
                    onUpdateSubmissionBubbleHeight = onUpdateSubmissionBubbleHeight,
                )
            }
            if (showReservedSpacer) {
                item(key = "reserved-turn-spacer", contentType = ChatRowContentType.ReservedSpacer) {
                    Spacer(Modifier.fillMaxWidth().height(reservedSpacerHeight))
                }
            }
            if (showBottomHistoryStatus) {
                item(key = "history-loading", contentType = ChatRowContentType.HistoryStatus) {
                    HistoryStatus(loading = historyLoading, error = history.historyError)
                }
            }
        }
    }
}

@Composable
private fun HistoryStatus(loading: Boolean, error: UiText?) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (error != null) Text(error.asString(), color = MaterialTheme.colorScheme.error)
        else LoadingPill(loading)
    }
}
