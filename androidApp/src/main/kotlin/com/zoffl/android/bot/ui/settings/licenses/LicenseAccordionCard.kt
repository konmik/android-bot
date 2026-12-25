package com.zoffl.android.bot.ui.settings.licenses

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.LicenseFamily
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import kotlinx.coroutines.launch

@Composable
fun LicenseAccordionCard(
    group: LicenseAccordionGroup,
    expanded: Boolean,
    expandedComponentId: String?,
    onToggleGroup: () -> Unit,
    onOpenFamily: (LicenseFamily) -> Unit,
    onToggleComponent: (String) -> Unit,
    copyComponent: suspend (LicensedComponentUi) -> LicenseCopyFeedback,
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
                        key(component.id) {
                            LicenseComponentCard(
                                component = component,
                                expanded = expandedComponentId == component.id,
                                onToggle = { onToggleComponent(component.id) },
                                onOpenFamily = { component.family?.let(onOpenFamily) },
                                copyComponent = { copyComponent(component) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LicenseComponentCard(
    component: LicensedComponentUi,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenFamily: () -> Unit,
    copyComponent: suspend () -> LicenseCopyFeedback,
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
                    onOpenFamily = onOpenFamily,
                    copyComponent = copyComponent,
                )
            }
        }
    }
}

@Composable
private fun LicenseComponentHeader(component: LicensedComponentUi, expanded: Boolean) {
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
    component: LicensedComponentUi,
    onOpenFamily: () -> Unit,
    copyComponent: suspend () -> LicenseCopyFeedback,
) {
    val scope = rememberCoroutineScope()
    val copyVersion = remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<LicenseCopyFeedback?>(null) }

    Text(component.copyright, style = MaterialTheme.typography.bodySmall)
    Text(
        stringResource(R.string.licenses_source_line, component.sourceUrl),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    LicenseComponentNotice(component.notice)
    LicenseComponentActions(
        licenseId = component.licenseId,
        hasFamily = component.family != null,
        onOpenFamily = onOpenFamily,
        onCopy = {
            val version = copyVersion.intValue + 1
            copyVersion.intValue = version
            scope.launch {
                val result = copyComponent()
                if (copyVersion.intValue == version) feedback = result
            }
        },
    )
    LicenseCopyStatus(feedback)
}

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
    hasFamily: Boolean,
    onOpenFamily: () -> Unit,
    onCopy: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (hasFamily) {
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
fun LicenseCopyStatus(feedback: LicenseCopyFeedback?) {
    if (feedback == null) return
    Text(
        feedback.message,
        style = MaterialTheme.typography.bodySmall,
        color = if (feedback.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}
