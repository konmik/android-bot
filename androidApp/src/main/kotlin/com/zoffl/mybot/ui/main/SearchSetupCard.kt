package com.zoffl.mybot.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.zoffl.mybot.ui.components.SetupCard

@Composable
fun SearchSetupCard(onSettings: () -> Unit, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Set up web search",
        description = "Choose a default search engine in Settings so your bot can search the web.",
        detail = "Web search becomes available when an engine is set up.",
        actionLabel = "Set up web search",
        onAction = onSettings,
        modifier = modifier,
    )
}
