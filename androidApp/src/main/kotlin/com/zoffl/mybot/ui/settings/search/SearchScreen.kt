package com.zoffl.mybot.ui.settings.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.SearchSettings
import org.koin.compose.koinInject

@Composable
internal fun SearchScreen(settings: SearchSettings = koinInject(),
    model: SearchViewModel = viewModel { SearchViewModel(settings) }) {
    val state by model.state.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("SearXNG runs on your phone. Select search engines independently of your AI provider.")
        SearchEngine.entries.forEach { engine ->
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = engine.id in state.preferences.engines, enabled = !state.busy,
                        onCheckedChange = { model.select(engine, it) })
                    Text(engine.title)
                }
                if (engine.requiresKey) {
                    val saved = engine.id in state.preferences.configuredKeys
                    val removing = saved && state.keyChanges[engine.id]?.isBlank() == true
                    OutlinedTextField(
                        value = state.keyChanges[engine.id].orEmpty(),
                        onValueChange = { model.editKey(engine, it) },
                        label = { Text("${engine.title} API key") },
                        placeholder = { Text(if (saved && !removing) "Saved key" else "Enter API key") },
                        supportingText = { Text(when {
                            removing -> "The saved key will be removed when you save."
                            saved -> "Leave unchanged to keep the saved key."
                            else -> "This engine requires your API key."
                        }) },
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !state.busy,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (saved) TextButton(enabled = !state.busy, onClick = { model.editKey(engine, "") }) { Text("Remove saved key") }
                }
            }
        }
        state.message?.let { Text(it) }
        Button(enabled = !state.busy, onClick = model::save) { Text("Save") }
    }
}
