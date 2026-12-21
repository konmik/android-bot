package com.zoffl.mybot.ui.settings.licenses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.ComponentLayer
import com.zoffl.mybot.gateway.settings.LicenseCatalog
import com.zoffl.mybot.gateway.settings.LicenseFamily
import com.zoffl.mybot.gateway.settings.LicensedComponent
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsSearchField
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

data class LicenseAccordionGroup(
    val key: String,
    val title: String,
    val items: List<LicensedComponent>,
)

fun layerDisplayName(layer: ComponentLayer): String = when (layer) {
    ComponentLayer.AndroidApp -> "Android app"
    ComponentLayer.AgentRuntime -> "Agent runtime"
    ComponentLayer.LinuxEnvironment -> "Linux environment"
}

private fun anyContains(values: List<String?>, trimmed: String): Boolean {
    for (value in values) {
        if (value != null && value.contains(trimmed, ignoreCase = true)) return true
    }
    return false
}

private fun matchesComponent(
    component: LicensedComponent,
    familyName: String?,
    trimmed: String,
): Boolean = anyContains(
    listOf(
        component.name,
        component.version,
        component.licenseId,
        component.spdx,
        component.copyright,
        layerDisplayName(component.layer),
        familyName,
        component.notice,
    ),
    trimmed,
)

private fun filterMatchingComponents(
    components: List<LicensedComponent>,
    familiesById: Map<String, LicenseFamily>,
    trimmed: String,
): List<LicensedComponent> {
    val result = ArrayList<LicensedComponent>()
    for (component in components) {
        if (matchesComponent(component, familiesById[component.licenseId]?.name, trimmed)) {
            result.add(component)
        }
    }
    return result
}

private fun filterComponents(
    catalog: LicenseCatalog,
    trimmed: String,
): List<LicensedComponent> {
    if (trimmed.isEmpty()) return catalog.components
    val familiesById = catalog.families.associateBy { it.id }
    return filterMatchingComponents(catalog.components, familiesById, trimmed)
}

private fun layerGroupOrNull(
    layer: ComponentLayer,
    items: List<LicensedComponent>?,
): LicenseAccordionGroup? {
    if (items == null || items.isEmpty()) return null
    return LicenseAccordionGroup(
        key = layer.name,
        title = layerDisplayName(layer),
        items = items,
    )
}

private fun buildLayerGroups(
    grouped: Map<ComponentLayer, List<LicensedComponent>>,
): List<LicenseAccordionGroup> {
    val groups = ArrayList<LicenseAccordionGroup>()
    for (layer in ComponentLayer.entries) {
        val group = layerGroupOrNull(layer, grouped[layer])
        if (group != null) groups.add(group)
    }
    return groups
}

private fun groupByLayer(components: List<LicensedComponent>): List<LicenseAccordionGroup> =
    buildLayerGroups(components.groupBy { it.layer })

fun filterAndGroupLicenses(
    catalog: LicenseCatalog,
    query: String,
): List<LicenseAccordionGroup> = groupByLayer(filterComponents(catalog, query.trim()))

private fun StringBuilder.appendTrimmedParagraph(text: String?) {
    val trimmed = text?.trim()
    if (trimmed != null && trimmed.isNotEmpty()) {
        append("\n\n")
        append(trimmed)
    }
}

fun formatComponentNotice(component: LicensedComponent, family: LicenseFamily?): String = buildString {
    append(component.name)
    append(" ")
    append(component.version)
    append("\nLicense: ")
    append(component.spdx)
    append("\nLayer: ")
    append(layerDisplayName(component.layer))
    append("\n")
    append(component.copyright)
    append("\nSource: ")
    append(component.sourceUrl)
    appendTrimmedParagraph(component.notice)
    appendTrimmedParagraph(family?.text)
}

private fun stringSetSaver() = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() },
)

@Composable
fun LicensesScreen(model: LicensesViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var openGroups by rememberSaveable(stateSaver = stringSetSaver()) { mutableStateOf(emptySet()) }
    var hasCustomExpansion by rememberSaveable { mutableStateOf(false) }
    var expandedComponentId by rememberSaveable { mutableStateOf<String?>(null) }
    var dialogFamilyId by rememberSaveable { mutableStateOf<String?>(null) }
    var copyFeedback by remember { mutableStateOf<Pair<String, String>?>(null) }
    var dialogCopyStatus by remember { mutableStateOf<String?>(null) }

    SettingsPage(SettingsDestination.Licenses(), loading = state is LicensesUiState.Loading) {
        when (val current = state) {
            LicensesUiState.Loading -> Unit
            is LicensesUiState.Failed -> {
                Text(current.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
            }
            is LicensesUiState.Loaded -> {
                val catalog = current.catalog
                val groups = filterAndGroupLicenses(catalog, query)
                val familiesById = catalog.families.associateBy { it.id }
                val defaultOpen = groups.firstOrNull()?.let { setOf(it.key) }.orEmpty()
                val effectiveOpen = when {
                    query.isNotBlank() -> groups.map { it.key }.toSet()
                    hasCustomExpansion -> openGroups
                    else -> defaultOpen
                }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    item(key = "search") {
                        SettingsSearchField(query, { query = it }, "Filter by component or license")
                    }
                    if (groups.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                "No matching components",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                        }
                    } else {
                        items(groups, key = { it.key }) { group ->
                            val expanded = group.key in effectiveOpen
                            LicenseAccordionCard(
                                group = group,
                                expanded = expanded,
                                expandedComponentId = expandedComponentId,
                                familiesById = familiesById,
                                copyFeedback = copyFeedback,
                                onToggleGroup = {
                                    val base = if (hasCustomExpansion) openGroups else defaultOpen
                                    openGroups = if (group.key in base) base - group.key else base + group.key
                                    hasCustomExpansion = true
                                },
                                onOpenFamily = { family ->
                                    dialogCopyStatus = null
                                    dialogFamilyId = family.id
                                },
                                onToggleComponent = { id ->
                                    expandedComponentId = if (expandedComponentId == id) null else id
                                },
                                onCopyComponent = { component, family ->
                                    scope.launch {
                                        val result = model.copyText(formatComponentNotice(component, family))
                                        copyFeedback = when (result) {
                                            is Result.Success -> component.id to "Copied ${component.name} license"
                                            is Result.Failure -> component.id to result.error
                                        }
                                    }
                                },
                            )
                        }
                    }
                }

                val dialogFamily = dialogFamilyId?.let { familiesById[it] }
                if (dialogFamily != null) {
                    LicenseTextDialog(
                        family = dialogFamily,
                        status = dialogCopyStatus,
                        onCopy = {
                            scope.launch {
                                val result = model.copyText(dialogFamily.text)
                                dialogCopyStatus = when (result) {
                                    is Result.Success -> "Copied ${dialogFamily.id} text"
                                    is Result.Failure -> result.error
                                }
                            }
                        },
                        onDismiss = {
                            dialogFamilyId = null
                            dialogCopyStatus = null
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun LicenseAccordionCard(
    group: LicenseAccordionGroup,
    expanded: Boolean,
    expandedComponentId: String?,
    familiesById: Map<String, LicenseFamily>,
    copyFeedback: Pair<String, String>?,
    onToggleGroup: () -> Unit,
    onOpenFamily: (LicenseFamily) -> Unit,
    onToggleComponent: (String) -> Unit,
    onCopyComponent: (LicensedComponent, LicenseFamily?) -> Unit,
) {
    val countLabel = if (group.items.size == 1) "1 component" else "${group.items.size} components"
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Surface(
                onClick = onToggleGroup,
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(group.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            countLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        contentDescription = if (expanded) "Collapse ${group.title}" else "Expand ${group.title}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (component in group.items) {
                        val componentFamily = familiesById[component.licenseId]
                        val isExpanded = expandedComponentId == component.id
                        val status = if (copyFeedback?.first == component.id) copyFeedback.second else null
                        LicenseComponentCard(
                            component = component,
                            family = componentFamily,
                            expanded = isExpanded,
                            copyStatus = status,
                            onToggle = { onToggleComponent(component.id) },
                            onOpenFamily = { componentFamily?.let(onOpenFamily) },
                            onCopy = { onCopyComponent(component, componentFamily) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LicenseComponentCard(
    component: LicensedComponent,
    family: LicenseFamily?,
    expanded: Boolean,
    copyStatus: String?,
    onToggle: () -> Unit,
    onOpenFamily: () -> Unit,
    onCopy: () -> Unit,
) {
    Surface(
        onClick = onToggle,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LicenseComponentHeader(component = component, expanded = expanded)
            if (expanded) {
                LicenseComponentDetails(
                    component = component,
                    family = family,
                    copyStatus = copyStatus,
                    onOpenFamily = onOpenFamily,
                    onCopy = onCopy,
                )
            }
        }
    }
}

@Composable
private fun LicenseComponentHeader(component: LicensedComponent, expanded: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(component.name, style = MaterialTheme.typography.titleSmall)
            Text(
                "${component.version} - ${component.spdx}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LicenseExpandIcon(componentName = component.name, expanded = expanded)
    }
}

@Composable
private fun LicenseExpandIcon(componentName: String, expanded: Boolean) {
    val icon = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown
    Icon(
        imageVector = icon,
        contentDescription = expandIconDescription(componentName, expanded),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun expandIconDescription(componentName: String, expanded: Boolean): String =
    if (expanded) "Hide $componentName details" else "Show $componentName details"

@Composable
private fun LicenseComponentDetails(
    component: LicensedComponent,
    family: LicenseFamily?,
    copyStatus: String?,
    onOpenFamily: () -> Unit,
    onCopy: () -> Unit,
) {
    Text(component.copyright, style = MaterialTheme.typography.bodySmall)
    Text(
        "Source: ${component.sourceUrl}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    LicenseComponentNotice(trimmedNotice(component.notice))
    LicenseComponentActions(
        licenseId = component.licenseId,
        family = family,
        onOpenFamily = onOpenFamily,
        onCopy = onCopy,
    )
    LicenseComponentCopyStatus(copyStatus)
}

private fun trimmedNotice(notice: String?): String? {
    if (notice == null) return null
    return nonEmptyTrimmedNotice(notice.trim())
}

private fun nonEmptyTrimmedNotice(trimmed: String): String? =
    if (trimmed.isEmpty()) null else trimmed

@Composable
private fun LicenseComponentNotice(notice: String?) {
    if (notice == null) return
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            notice,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(10.dp),
        )
    }
}

@Composable
private fun LicenseComponentActions(
    licenseId: String,
    family: LicenseFamily?,
    onOpenFamily: () -> Unit,
    onCopy: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (family != null) {
            AppOutlinedButton(onClick = onOpenFamily) {
                Text("Full $licenseId text")
            }
        }
        AppOutlinedButton(onClick = onCopy) {
            Text("Copy")
        }
    }
}

@Composable
private fun LicenseComponentCopyStatus(copyStatus: String?) {
    if (copyStatus == null) return
    Text(
        copyStatus,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun LicenseTextDialog(
    family: LicenseFamily,
    status: String?,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${family.id} - ${family.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status != null) {
                    Text(
                        status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(
                            family.text,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onCopy) {
                Text("Copy")
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}
