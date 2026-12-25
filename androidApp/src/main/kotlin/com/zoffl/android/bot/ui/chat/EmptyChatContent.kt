package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.LocalReferenceLinkHandler
import com.mikepenz.markdown.compose.MarkdownSuccess
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.State
import com.zoffl.android.bot.R

@Composable
fun EmptyChatContent(
    state: ChatContentState.Empty,
    parsedInstructions: State?,
    modifier: Modifier = Modifier,
) {
    Box(modifier, contentAlignment = if (state is ChatContentState.Empty.General) Alignment.Center else Alignment.TopStart) {
        when (state) {
            ChatContentState.Empty.General -> GeneralChatInvitation()
            is ChatContentState.Empty.Bot -> BotChatIntroduction(state, parsedInstructions)
        }
    }
}

@Composable
private fun BotChatIntroduction(details: ChatContentState.Empty.Bot, parsedInstructions: State?) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.empty_chat_working_folder), modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text(details.workingFolder, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
        }
        details.instructions?.let { instructions ->
            HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.empty_chat_agents_file), modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                BotInstructionsMarkdown(instructions, parsedInstructions)
            }
        }
    }
}

@Composable
private fun BotInstructionsMarkdown(instructions: String, parsedInstructions: State?) {
    val typography = MaterialTheme.typography
    val markdownTypography = markdownTypography(
        h1 = typography.titleLarge,
        h2 = typography.titleMedium,
        h3 = typography.titleSmall,
        text = typography.bodyMedium,
        paragraph = typography.bodyMedium,
    )
    SelectionContainer {
        if (parsedInstructions is State.Success) {
            MarkdownScope(markdownTypography) { components ->
                CompositionLocalProvider(LocalReferenceLinkHandler provides parsedInstructions.referenceLinkHandler) {
                    MarkdownSuccess(parsedInstructions, components, Modifier.fillMaxWidth())
                }
            }
        } else {
            Text(instructions, style = typography.bodyMedium, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun GeneralChatInvitation() {
    Column(
        modifier = Modifier.widthIn(max = 322.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(R.string.empty_chat_invitation_title),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(R.string.empty_chat_invitation_body),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(R.string.empty_chat_capabilities_heading), modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            for (capability in listOf(
                R.string.empty_chat_capability_apps,
                R.string.empty_chat_capability_search,
                R.string.empty_chat_capability_notifications,
                R.string.empty_chat_capability_schedule,
                R.string.empty_chat_capability_records,
            )) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.alignBy { it.measuredHeight }.padding(bottom = 3.dp).size(4.dp).background(color, CircleShape))
                    Text(stringResource(capability), Modifier.alignByBaseline(), color = color, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
