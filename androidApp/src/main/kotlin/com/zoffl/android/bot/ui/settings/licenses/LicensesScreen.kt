package com.zoffl.android.bot.ui.settings.licenses

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ComponentLayer
import com.zoffl.android.bot.gateway.settings.LicenseFamily
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsSearchField
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

data class LicenseCopyFeedback(
    val message: String,
    val isError: Boolean,
)

data class LicenseAccordionGroup(
    val key: String,
    val title: String,
    val items: List<LicensedComponentUi>,
)

fun layerDisplayName(layer: ComponentLayer, resources: Resources): String = resources.getString(
    when (layer) {
        ComponentLayer.AndroidApp -> R.string.licenses_layer_android_app
        ComponentLayer.AgentRuntime -> R.string.licenses_layer_agent_runtime
        ComponentLayer.LinuxEnvironment -> R.string.licenses_layer_linux_environment
    },
)

private fun anyContains(values: List<String?>, trimmed: String): Boolean {
    for (value in values) {
        if (value != null && value.contains(trimmed, ignoreCase = true)) return true
    }
    return false
}

private fun matchesComponent(
    component: LicensedComponentUi,
    layerTitle: String,
    trimmed: String,
): Boolean = anyContains(
    listOf(
        component.name,
        component.version,
        component.licenseId,
        component.spdx,
        component.copyright,
        layerTitle,
        component.family?.name,
        component.notice,
    ),
    trimmed,
)

fun filterLicenseGroups(
    groups: List<LicenseLayerGroup>,
    query: String,
    resources: Resources,
): List<LicenseAccordionGroup> {
    val trimmed = query.trim()
    val result = ArrayList<LicenseAccordionGroup>()
    for (group in groups) {
        val title = layerDisplayName(group.layer, resources)
        val items = if (trimmed.isEmpty()) {
            group.items
        } else {
            group.items.filter { matchesComponent(it, title, trimmed) }
        }
        if (items.isNotEmpty()) {
            result.add(LicenseAccordionGroup(key = group.layer.name, title = title, items = items))
        }
    }
    return result
}

private fun StringBuilder.appendTrimmedParagraph(text: String?) {
    val trimmed = text?.trim()
    if (trimmed != null && trimmed.isNotEmpty()) {
        append("\n\n")
        append(trimmed)
    }
}

fun formatComponentNotice(component: LicensedComponentUi, resources: Resources): String = buildString {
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
    appendTrimmedParagraph(component.family?.text)
}

private fun toggleKeyInSet(keys: Set<String>, key: String): Set<String> =
    if (key in keys) keys - key else keys + key

private fun toLicenseCopyFeedback(result: Result<Unit, String>, copiedMessage: String): LicenseCopyFeedback =
    when (result) {
        is Result.Success -> LicenseCopyFeedback(copiedMessage, isError = false)
        is Result.Failure -> LicenseCopyFeedback(result.error, isError = true)
    }

private fun nullableStringSetSaver() = listSaver<Set<String>?, String>(
    save = { set ->
        if (set == null) emptyList() else listOf("custom") + set.toList()
    },
    restore = { list ->
        if (list.isEmpty()) null else list.drop(1).toSet()
    },
)

@Composable
fun LicensesScreen(model: LicensesViewModel = koinViewModel()) {
    val state by model.state.collectAsState()

    SettingsPage(SettingsDestination.Licenses(), loading = state is LicensesUiState.Loading) {
        when (val current = state) {
            LicensesUiState.Loading -> Unit
            is LicensesUiState.Failed -> {
                Text(current.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
            }
            is LicensesUiState.Loaded -> {
                LicensesLoadedContent(
                    loaded = current,
                    copyText = model::copyText,
                )
            }
        }
    }
}

@Composable
private fun LicensesLoadedContent(
    loaded: LicensesUiState.Loaded,
    copyText: suspend (String) -> Result<Unit, String>,
) {
    val resources = LocalResources.current
    var query by rememberSaveable { mutableStateOf("") }
    var customOpenGroups by rememberSaveable(stateSaver = nullableStringSetSaver()) { mutableStateOf<Set<String>?>(null) }
    var searchCollapsedGroups by remember(query) { mutableStateOf(emptySet<String>()) }
    var expandedComponentId by rememberSaveable { mutableStateOf<String?>(null) }
    var dialogFamilyId by rememberSaveable { mutableStateOf<String?>(null) }

    val groups = remember(loaded.groups, query, resources) {
        filterLicenseGroups(loaded.groups, query, resources)
    }
    val defaultOpen = remember(groups) { groups.firstOrNull()?.let { setOf(it.key) }.orEmpty() }
    val searching = query.isNotBlank()

    val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp + navigationBottom),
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
                val expanded = if (searching) {
                    group.key !in searchCollapsedGroups
                } else {
                    group.key in (customOpenGroups ?: defaultOpen)
                }
                LicenseAccordionCard(
                    group = group,
                    expanded = expanded,
                    expandedComponentId = expandedComponentId,
                    onToggleGroup = {
                        if (searching) {
                            searchCollapsedGroups = toggleKeyInSet(searchCollapsedGroups, group.key)
                        } else {
                            customOpenGroups = toggleKeyInSet(customOpenGroups ?: defaultOpen, group.key)
                        }
                    },
                    onOpenFamily = { family -> dialogFamilyId = family.id },
                    onToggleComponent = { id ->
                        expandedComponentId = if (expandedComponentId == id) null else id
                    },
                    copyComponent = { component ->
                        toLicenseCopyFeedback(
                            result = copyText(formatComponentNotice(component, resources)),
                            copiedMessage = resources.getString(R.string.licenses_copied_component, component.name),
                        )
                    },
                )
            }
        }
    }

    val dialogFamily = dialogFamilyId?.let { loaded.familiesById[it] }
    if (dialogFamily != null) {
        key(dialogFamily.id) {
            LicenseTextModal(
                family = dialogFamily,
                copyLicenseText = {
                    toLicenseCopyFeedback(
                        result = copyText(dialogFamily.text),
                        copiedMessage = resources.getString(R.string.licenses_copied_family, dialogFamily.id),
                    )
                },
                onDismiss = { dialogFamilyId = null },
            )
        }
    }
}

private val paragraphBreak = Regex("""\n\s*\n+""")
private val leadingSpaces = Regex("""[ \t]+""")

fun formatLicenseTextForDisplay(text: String): String =
    text.replace("\r\n", "\n")
        .trim()
        .split(paragraphBreak)
        .map { paragraph ->
            paragraph.lines()
                .map { it.trim().replace(leadingSpaces, " ") }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
        }
        .filter { it.isNotEmpty() }
        .joinToString("\n\n")

@Composable
private fun LicenseTextModal(
    family: LicenseFamily,
    copyLicenseText: suspend () -> LicenseCopyFeedback,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val copyVersion = remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<LicenseCopyFeedback?>(null) }
    val displayText = remember(family.text) { formatLicenseTextForDisplay(family.text) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.common_pair_dash, family.id, family.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LicenseCopyStatus(feedback)
                HorizontalDivider()
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                ) {
                    SelectionContainer {
                        Text(
                            displayText,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                }
                HorizontalDivider()
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    val version = copyVersion.intValue + 1
                    copyVersion.intValue = version
                    scope.launch {
                        val result = copyLicenseText()
                        if (copyVersion.intValue == version) feedback = result
                    }
                },
            ) {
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
