package com.zoffl.mybot.ui.settings.licenses

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ComponentLayer
import com.zoffl.mybot.gateway.settings.LicenseCatalog
import com.zoffl.mybot.gateway.settings.LicenseFamily
import com.zoffl.mybot.gateway.settings.LicensedComponent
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

@StringRes
fun layerDisplayNameRes(layer: ComponentLayer): Int = when (layer) {
    ComponentLayer.AndroidApp -> R.string.licenses_layer_android_app
    ComponentLayer.AgentRuntime -> R.string.licenses_layer_agent_runtime
    ComponentLayer.LinuxEnvironment -> R.string.licenses_layer_linux_environment
}

fun layerDisplayName(layer: ComponentLayer, resources: Resources): String =
    resources.getString(layerDisplayNameRes(layer))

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
    resources: Resources,
): Boolean = anyContains(
    listOf(
        component.name,
        component.version,
        component.licenseId,
        component.spdx,
        component.copyright,
        layerDisplayName(component.layer, resources),
        familyName,
        component.notice,
    ),
    trimmed,
)

private fun filterMatchingComponents(
    components: List<LicensedComponent>,
    familiesById: Map<String, LicenseFamily>,
    trimmed: String,
    resources: Resources,
): List<LicensedComponent> {
    val result = ArrayList<LicensedComponent>()
    for (component in components) {
        if (matchesComponent(component, familiesById[component.licenseId]?.name, trimmed, resources)) {
            result.add(component)
        }
    }
    return result
}

private fun filterComponents(
    catalog: LicenseCatalog,
    trimmed: String,
    resources: Resources,
): List<LicensedComponent> {
    if (trimmed.isEmpty()) return catalog.components
    val familiesById = catalog.families.associateBy { it.id }
    return filterMatchingComponents(catalog.components, familiesById, trimmed, resources)
}

private fun layerGroupOrNull(
    layer: ComponentLayer,
    items: List<LicensedComponent>?,
    resources: Resources,
): LicenseAccordionGroup? {
    if (items == null || items.isEmpty()) return null
    return LicenseAccordionGroup(
        key = layer.name,
        title = layerDisplayName(layer, resources),
        items = items,
    )
}

private fun buildLayerGroups(
    grouped: Map<ComponentLayer, List<LicensedComponent>>,
    resources: Resources,
): List<LicenseAccordionGroup> {
    val groups = ArrayList<LicenseAccordionGroup>()
    for (layer in ComponentLayer.entries) {
        val group = layerGroupOrNull(layer, grouped[layer], resources)
        if (group != null) groups.add(group)
    }
    return groups
}

private fun groupByLayer(components: List<LicensedComponent>, resources: Resources): List<LicenseAccordionGroup> =
    buildLayerGroups(components.groupBy { it.layer }, resources)

fun filterAndGroupLicenses(
    catalog: LicenseCatalog,
    query: String,
    resources: Resources,
): List<LicenseAccordionGroup> = groupByLayer(filterComponents(catalog, query.trim(), resources), resources)

private fun StringBuilder.appendTrimmedParagraph(text: String?) {
    val trimmed = text?.trim()
    if (trimmed != null && trimmed.isNotEmpty()) {
        append("\n\n")
        append(trimmed)
    }
}

fun formatComponentNotice(component: LicensedComponent, family: LicenseFamily?, resources: Resources): String = buildString {
    append(component.name)
    append(" ")
    append(component.version)
    append("\n")
    append(resources.getString(R.string.licenses_copy_license_line, component.spdx))
    append("\n")
    append(resources.getString(R.string.licenses_copy_layer_line, layerDisplayName(component.layer, resources)))
    append("\n")
    append(component.copyright)
    append("\n")
    append(resources.getString(R.string.licenses_source_line, component.sourceUrl))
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
    val resources = LocalResources.current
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
                val groups = filterAndGroupLicenses(catalog, query, resources)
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
                        SettingsSearchField(query, { query = it }, stringResource(R.string.licenses_filter_label))
                    }
                    if (groups.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                stringResource(R.string.licenses_empty),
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
                                        val result = model.copyText(formatComponentNotice(component, family, resources))
                                        copyFeedback = when (result) {
                                            is Result.Success -> component.id to resources.getString(R.string.licenses_copied_component, component.name)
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
                                    is Result.Success -> resources.getString(R.string.licenses_copied_family, dialogFamily.id)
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
private fun LicenseTextDialog(
    family: LicenseFamily,
    status: String?,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.common_pair_dash, family.id, family.name)) },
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
                Text(stringResource(R.string.common_copy))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_close))
            }
        },
    )
}
