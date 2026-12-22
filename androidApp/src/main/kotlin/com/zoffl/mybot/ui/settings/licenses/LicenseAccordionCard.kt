package com.zoffl.mybot.ui.settings.licenses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.LicenseFamily
import com.zoffl.mybot.gateway.settings.LicensedComponent
import com.zoffl.mybot.ui.components.AppOutlinedButton

@Composable
fun LicenseAccordionCard(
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
    val countLabel = pluralStringResource(R.plurals.licenses_component_count, group.items.size, group.items.size)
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
                        contentDescription = stringResource(if (expanded) R.string.licenses_collapse_group else R.string.licenses_expand_group, group.title),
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
                stringResource(R.string.common_pair_dash, component.version, component.spdx),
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

@Composable
private fun expandIconDescription(componentName: String, expanded: Boolean): String =
    stringResource(if (expanded) R.string.licenses_hide_details else R.string.licenses_show_details, componentName)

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
        stringResource(R.string.licenses_source_line, component.sourceUrl),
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
                Text(stringResource(R.string.licenses_full_text_button, licenseId))
            }
        }
        AppOutlinedButton(onClick = onCopy) {
            Text(stringResource(R.string.common_copy))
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
