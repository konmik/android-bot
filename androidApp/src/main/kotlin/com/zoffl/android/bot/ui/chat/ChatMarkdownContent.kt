package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.compose.LocalImageTransformer
import com.mikepenz.markdown.compose.LocalMarkdownAnimations
import com.mikepenz.markdown.compose.LocalMarkdownAnnotator
import com.mikepenz.markdown.compose.LocalMarkdownColors
import com.mikepenz.markdown.compose.LocalMarkdownComponents
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownExtendedSpans
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.LocalMarkdownPadding
import com.mikepenz.markdown.compose.LocalMarkdownTypography
import com.mikepenz.markdown.compose.LocalReferenceLinkHandler
import com.mikepenz.markdown.compose.MarkdownSuccess
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownExtendedSpans
import com.mikepenz.markdown.model.markdownInlineContent
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.parseMarkdown
import com.mikepenz.markdown.model.rememberMarkdownState
import com.zoffl.android.bot.gateway.runtime.ChatRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

class ParsedMarkdownCache(private val maxEntries: Int = 64) {
    private val entries = object : LinkedHashMap<String, State.Success>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State.Success>): Boolean =
            size > maxEntries
    }

    @Synchronized
    operator fun get(content: String): State.Success? = entries[content]

    @Synchronized
    operator fun set(content: String, state: State.Success) {
        entries[content] = state
    }
}

val LocalParsedMarkdownCache = compositionLocalOf { ParsedMarkdownCache() }

fun interface AssistantContentPlacementListener {
    fun onContentPlaced(content: String, heightPx: Int)
}

fun pruneRowCaches(
    rows: List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    reservedRowHeights: MutableMap<String, Int>,
) {
    val activeKeys = rows.mapTo(HashSet(rows.size)) { it.item.key }
    parsedMessages.keys.retainAll(activeKeys)
    measuredMessages.keys.retainAll(activeKeys)
    reservedRowHeights.keys.retainAll(activeKeys)
}

private fun isParsedUpToDate(parsedMessages: Map<String, State.Success>, key: String, text: String): Boolean =
    parsedMessages[key]?.content == text

private fun unparsedAssistantEntry(
    entry: ChatListRow,
    parsedMessages: Map<String, State.Success>,
): Pair<String, String>? {
    val row = entry.item.row as? ChatTimelineRow.Message ?: return null
    if (row.role != ChatRole.Assistant || isParsedUpToDate(parsedMessages, entry.item.key, row.text)) return null
    return entry.item.key to row.text
}

fun pendingAssistantMarkdown(
    rows: List<ChatListRow>,
    parsedMessages: Map<String, State.Success>,
): List<Pair<String, String>> = rows.asReversed().mapNotNull { unparsedAssistantEntry(it, parsedMessages) }

private fun matchesMessageText(row: ChatListRow, key: String, text: String): Boolean {
    if (row.item.key != key) return false
    return hasTimelineMessageText(row.item.row, text)
}

private fun hasTimelineMessageText(row: ChatTimelineRow, text: String): Boolean =
    if (row is ChatTimelineRow.Message) row.text == text else false

private fun isRowTextCurrent(rows: List<ChatListRow>, key: String, text: String): Boolean =
    rows.any { matchesMessageText(it, key, text) }

private fun storeParsedMarkdownIfCurrent(
    key: String,
    text: String,
    parsed: State.Success?,
    latestRows: List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
) {
    if (parsed == null || isParsedUpToDate(parsedMessages, key, text)) return
    if (isRowTextCurrent(latestRows, key, text)) parsedMessages[key] = parsed
}

private suspend fun parseMarkdownOnDefault(
    text: String,
    flavour: GFMFlavourDescriptor,
): State.Success? = withContext(Dispatchers.Default) {
    val parseContext = currentCoroutineContext()
    val parser = MarkdownParser(flavour, cancellationToken = CancellationToken { parseContext.ensureActive() })
    val result = parseMarkdown(text, flavour = flavour, parser = parser)
    parseContext.ensureActive()
    result as? State.Success
}

@Composable
fun rememberParsedMarkdown(content: String?): State? {
    if (content == null) return null
    val cache = LocalParsedMarkdownCache.current
    return cache[content] ?: collectAndCacheMarkdown(content, cache)
}

@Composable
private fun collectAndCacheMarkdown(
    content: String,
    cache: ParsedMarkdownCache,
): State? {
    val state = rememberMarkdownState(content, retainState = true, immediate = false).state.collectAsState().value
    if (state is State.Success) cache[content] = state
    return nonLoadingMarkdownState(state)
}

private fun nonLoadingMarkdownState(state: State): State? =
    if (state is State.Loading) null else state

private suspend fun parseSingleAssistantMessage(
    key: String,
    text: String,
    flavour: GFMFlavourDescriptor,
    getLatestRows: () -> List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
) = coroutineScope {
    currentCoroutineContext().ensureActive()
    if (isParsedUpToDate(parsedMessages, key, text)) return@coroutineScope
    val parsed = parseMarkdownOnDefault(text, flavour)
    currentCoroutineContext().ensureActive()
    storeParsedMarkdownIfCurrent(key, text, parsed, getLatestRows(), parsedMessages)
}

suspend fun parsePendingAssistantMessages(
    pending: List<Pair<String, String>>,
    getLatestRows: () -> List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
) = coroutineScope {
    val flavour = GFMFlavourDescriptor()
    for ((key, text) in pending) {
        parseSingleAssistantMessage(key, text, flavour, getLatestRows, parsedMessages)
    }
}

private fun markdownCacheCandidate(
    displayedMarkdown: State,
    content: String,
    cachedMarkdown: State.Success?,
): State.Success? {
    if (displayedMarkdown !is State.Success) return null
    if (displayedMarkdown.content != content || cachedMarkdown?.content == content) return null
    return displayedMarkdown
}

private fun measuredMarkdownContent(displayedMarkdown: State, fallbackContent: String): String? =
    if (displayedMarkdown is State.Success) displayedMarkdown.content
    else measuredFallbackMarkdownContent(displayedMarkdown, fallbackContent)

private fun measuredFallbackMarkdownContent(displayedMarkdown: State, fallbackContent: String): String? =
    if (displayedMarkdown is State.Error) fallbackContent else null

private fun handleMarkdownPlaced(
    itemKey: String,
    content: String,
    heightPx: Int,
    displayedMarkdown: State,
    cachedCandidate: State.Success?,
    parsedMessages: MutableMap<String, State.Success>,
    onContentPlaced: AssistantContentPlacementListener?,
) {
    if (cachedCandidate != null) parsedMessages[itemKey] = cachedCandidate
    if (onContentPlaced == null) return
    val measuredContent = measuredMarkdownContent(displayedMarkdown, content) ?: return
    onContentPlaced.onContentPlaced(measuredContent, heightPx)
}

private fun markdownPlacementModifier(
    itemKey: String,
    content: String,
    displayedMarkdown: State,
    cachedCandidate: State.Success?,
    parsedMessages: MutableMap<String, State.Success>,
    onContentPlaced: AssistantContentPlacementListener?,
): Modifier {
    if (onContentPlaced == null && cachedCandidate == null) return Modifier
    return Modifier.onPlaced { coordinates ->
        handleMarkdownPlaced(itemKey, content, coordinates.size.height, displayedMarkdown, cachedCandidate, parsedMessages, onContentPlaced)
    }
}

private fun cachedMarkdownIfCurrent(cachedMarkdown: State.Success, content: String): State.Success? =
    if (cachedMarkdown.content == content) cachedMarkdown else null

private fun matchingCachedMarkdown(cachedMarkdown: State.Success?, content: String): State.Success? =
    if (cachedMarkdown != null) cachedMarkdownIfCurrent(cachedMarkdown, content) else null

private fun preResolvedMarkdown(
    content: String,
    cachedMarkdown: State.Success?,
    newestMarkdownState: State?,
): State? = newestMarkdownState ?: matchingCachedMarkdown(cachedMarkdown, content)

private fun fallbackLoadingMarkdown(parsed: State, cachedMarkdown: State.Success?): State =
    cachedMarkdown ?: parsed

private fun preferCachedWhileLoading(parsed: State, cachedMarkdown: State.Success?): State =
    if (parsed is State.Loading) fallbackLoadingMarkdown(parsed, cachedMarkdown) else parsed

@Composable
private fun resolveDisplayedMarkdown(
    content: String,
    cachedMarkdown: State.Success?,
    newestMarkdownState: State?,
    parseImmediately: Boolean,
): State {
    val preResolved = preResolvedMarkdown(content, cachedMarkdown, newestMarkdownState)
    if (preResolved != null) return preResolved
    val parsed = rememberMarkdownState(content, retainState = true, immediate = parseImmediately).state.collectAsState().value
    return preferCachedWhileLoading(parsed, cachedMarkdown)
}

@Composable
fun MarkdownScope(
    typography: MarkdownTypography,
    content: @Composable (MarkdownComponents) -> Unit,
) {
    val markdownColors = markdownColor()
    val markdownPadding = markdownPadding()
    val markdownDimens = markdownDimens(codeBackgroundCornerSize = 8.dp)
    val markdownAnimations = markdownAnimations(animateTextSize = { this })
    val markdownExtendedSpans = markdownExtendedSpans()
    val markdownInlineContent = markdownInlineContent()
    val markdownImageTransformer = remember { NoOpImageTransformerImpl() }
    val markdownAnnotator = remember { markdownAnnotator() }
    val markdownComponents = remember {
        markdownComponents(checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) })
    }
    CompositionLocalProvider(
        LocalMarkdownPadding provides markdownPadding,
        LocalMarkdownDimens provides markdownDimens,
        LocalMarkdownColors provides markdownColors,
        LocalMarkdownTypography provides typography,
        LocalImageTransformer provides markdownImageTransformer,
        LocalMarkdownAnnotator provides markdownAnnotator,
        LocalMarkdownExtendedSpans provides markdownExtendedSpans,
        LocalMarkdownInlineContent provides markdownInlineContent,
        LocalMarkdownComponents provides markdownComponents,
        LocalMarkdownAnimations provides markdownAnimations,
    ) {
        content(markdownComponents)
    }
}

@Composable
fun ChatMarkdownScope(
    content: @Composable (TextStyle, MarkdownComponents) -> Unit,
) {
    val onSurfaceColor = MaterialTheme.colorScheme.onSurface
    val messageTextStyle = remember(onSurfaceColor) {
        TextStyle(
            color = onSurfaceColor,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.Normal,
            fontSize = 15.sp,
            lineHeight = 24.sp,
        )
    }
    val markdownTypography = markdownTypography(
        h1 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold) },
        h2 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold) },
        h3 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold) },
        h4 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold) },
        h5 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold) },
        h6 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold) },
        text = messageTextStyle,
        paragraph = messageTextStyle,
        ordered = messageTextStyle,
        inlineCode = messageTextStyle,
        code = remember(messageTextStyle) { messageTextStyle.copy(fontFamily = FontFamily.Monospace) },
    )
    MarkdownScope(markdownTypography) { markdownComponents ->
        content(messageTextStyle, markdownComponents)
    }
}

@Composable
fun AssistantMarkdownRow(
    itemKey: String,
    content: String,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    parseImmediately: Boolean,
    components: MarkdownComponents,
    modifier: Modifier = Modifier,
    onContentPlaced: AssistantContentPlacementListener? = null,
) {
    val cachedMarkdown = parsedMessages[itemKey]
    val displayedMarkdown = resolveDisplayedMarkdown(content, cachedMarkdown, newestMarkdownState, parseImmediately)
    val cachedCandidate = markdownCacheCandidate(displayedMarkdown, content, cachedMarkdown)
    val placementModifier = markdownPlacementModifier(itemKey, content, displayedMarkdown, cachedCandidate, parsedMessages, onContentPlaced)
    val contentModifier = Modifier.fillMaxWidth().then(placementModifier)
    SelectionContainer(modifier) {
        CompositionLocalProvider(LocalReferenceLinkHandler provides displayedMarkdown.referenceLinkHandler) {
            when (displayedMarkdown) {
                is State.Success -> MarkdownSuccess(displayedMarkdown, components, contentModifier)
                else -> Box(contentModifier)
            }
        }
    }
}
