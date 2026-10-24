package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.ModelRef

@Composable
internal fun ModelPicker(
    models: List<AvailableModel>,
    currentModel: ModelRef?,
    defaultModel: ModelRef?,
    canSelectCurrent: Boolean,
    enabled: Boolean,
    error: String?,
    onSelect: (ModelRef, Boolean) -> Unit,
    onSignIn: () -> Unit,
    onDismiss: () -> Unit,
    onQuery: ((String, String?) -> Unit)? = null,
    scope: String = "all",
    hasScopes: Boolean = false,
    refreshing: Boolean = false,
    refreshError: String? = null,
    diagnostics: List<String> = emptyList(),
) {
    var search by remember { mutableStateOf("") }
    var choice by remember(currentModel) { mutableStateOf(currentModel) }
    val filteredModels = models
    var queryStarted by remember { mutableStateOf(false) }
    LaunchedEffect(search) {
        if (queryStarted) onQuery?.invoke(search, scope)
        queryStarted = true
    }
    val available = choice != null && filteredModels.any { it.ref == choice }
    AlertDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        title = { Text("Choose model") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Only showing models from configured providers.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onSignIn, enabled = enabled) { Text("Add provider") }
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Search models") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    shape = RoundedCornerShape(16.dp),
                    singleLine = true,
                    enabled = enabled,
                )
                if (hasScopes) Row {
                    TextButton(onClick = { onQuery?.invoke(search, "all") }, enabled = enabled) { RadioButton(selected = scope == "all", onClick = null); Text("All models") }
                    TextButton(onClick = { onQuery?.invoke(search, "scoped") }, enabled = enabled) { RadioButton(selected = scope == "scoped", onClick = null); Text("Scoped models") }
                }
                if (refreshing) Text("Refreshing model catalogs...", style = MaterialTheme.typography.bodySmall)
                refreshError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                diagnostics.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp).selectableGroup()) {
                    items(filteredModels, key = { "${it.provider}/${it.modelId}" }) { model ->
                        val isSelected = model.ref == choice
                        Surface(
                            selected = isSelected,
                            onClick = { choice = model.ref },
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        ) {
                            Row(
                                modifier = Modifier.heightIn(min = 72.dp).padding(horizontal = 12.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = isSelected, onClick = null)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(model.name, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        "${model.provider} / ${model.modelId}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (model.ref == currentModel) Text("Current", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary)
                                        if (model.ref == defaultModel) Text("Default", style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            }
                        }
                    }
                    if (filteredModels.isEmpty()) item {
                        Text(
                            "No models found.",
                            modifier = Modifier.padding(vertical = 16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { choice?.let { onSelect(it, true) } },
                    enabled = enabled && available && (currentModel == null || canSelectCurrent)) { Text("Set as default") }
                TextButton(onClick = { choice?.let { onSelect(it, false) } },
                    enabled = enabled && available && canSelectCurrent) { Text("Select") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = enabled) { Text("Cancel") } },
    )
}
