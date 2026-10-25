package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog

@Composable
internal fun DefaultModelScreen(
    catalog: ProviderCatalog,
    enabled: Boolean,
    error: String?,
    onSelect: (ModelRef) -> Unit,
    onQuery: (String, String?) -> Unit,
    onAddProvider: () -> Unit,
    onRetry: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    LaunchedEffect(search) { onQuery(search, catalog.scope) }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            BasicTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search models" },
                textStyle = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                singleLine = true,
                enabled = enabled,
                decorationBox = { field ->
                    Row(Modifier.heightIn(min = 52.dp).padding(horizontal = 20.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                            if (search.isEmpty()) Text("Search models", style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            field()
                        }
                    }
                },
            )
        }
        Column {
            Text("Only showing models from configured providers.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onAddProvider, enabled = enabled) { Text("Add provider") }
        }
        if (catalog.hasScopes) Row {
            TextButton(onClick = { onQuery(search, "all") }, enabled = enabled) {
                RadioButton(selected = catalog.scope == "all", onClick = null)
                Text("All models")
            }
            TextButton(onClick = { onQuery(search, "scoped") }, enabled = enabled) {
                RadioButton(selected = catalog.scope == "scoped", onClick = null)
                Text("Scoped models")
            }
        }
        if (catalog.refreshing) Text("Refreshing model catalogs...", style = MaterialTheme.typography.bodySmall)
        catalog.refreshError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        catalog.diagnostics.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        error?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry, enabled = enabled) { Text("Retry") }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(catalog.models, key = { "${it.provider}/${it.modelId}" }) { model ->
                val selected = model.ref == catalog.defaultModel
                Surface(selected = selected, onClick = { onSelect(model.ref) }, enabled = enabled,
                    modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
                    shape = RoundedCornerShape(16.dp),
                    color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent) {
                    Row(Modifier.heightIn(min = 94.dp).padding(horizontal = 12.dp, vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected, onClick = null)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(model.name, style = MaterialTheme.typography.bodyLarge)
                            Text("${model.provider} / ${model.modelId}", style = MaterialTheme.typography.bodySmall,
                                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if (catalog.models.isEmpty()) item {
                Text("No models found.", modifier = Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
