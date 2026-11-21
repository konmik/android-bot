package com.zoffl.mybot.ui.chat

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun EmptyChatContent(
    isGeneralChat: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (isGeneralChat) {
            GeneralChatInvitation()
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Start a conversation", style = MaterialTheme.typography.titleLarge)
                Text("Your messages stay in this conversation.", style = MaterialTheme.typography.bodyMedium)
            }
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
            "What would you like to do?",
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        Text(
            "Ask a question, get help with an app, or tell me to create a bot.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("Your bot can:", modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            for (capability in listOf(
                "Use apps (in the background by default).",
                "Search the web",
                "Send you notifications.",
                "Repeat its action on a schedule.",
                "Save and look up records.",
            )) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.alignBy { it.measuredHeight }.padding(bottom = 3.dp).size(4.dp).background(color, CircleShape))
                    Text(capability, Modifier.alignByBaseline(), color = color, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
