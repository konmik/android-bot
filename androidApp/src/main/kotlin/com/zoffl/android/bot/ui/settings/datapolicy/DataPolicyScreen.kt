package com.zoffl.android.bot.ui.settings.datapolicy

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.DataPolicyCategory
import com.zoffl.android.bot.gateway.settings.DataPolicyDocument
import com.zoffl.android.bot.gateway.settings.DataPolicyEntry
import com.zoffl.android.bot.gateway.settings.DataPolicySection
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.util.Result
import java.util.Locale
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private data class CopyFeedback(
    val message: String,
    val isError: Boolean,
)

fun filterPolicySections(
    document: DataPolicyDocument,
    category: DataPolicyCategory?,
): List<DataPolicySection> =
    if (category == null) document.sections else document.sections.filter { it.category == category }

private fun StringBuilder.appendSectionText(section: DataPolicySection) {
    append("\n\n")
    append(section.title.uppercase(Locale.ROOT))
    for (entry in section.items) {
        append("\n- ")
        append(entry.label)
        append(": ")
        append(entry.text)
    }
}

fun formatPlainTextPolicy(document: DataPolicyDocument, resources: Resources): String = buildString {
    append(resources.getString(R.string.data_policy_plain_heading, BuildConfig.APP_NAME))
    append("\n")
    append(resources.getString(R.string.data_policy_plain_package, BuildConfig.APPLICATION_ID))
    append("\n")
    append(resources.getString(R.string.data_policy_plain_developer, document.developer))
    append("\n")
    append(resources.getString(R.string.data_policy_plain_contact, document.contact))
    append("\n")
    append(resources.getString(R.string.data_policy_plain_effective_date, document.effectiveDate))
    append("\n\n")
    append(resources.getString(R.string.data_policy_plain_short_version))
    for (paragraph in document.shortVersion) {
        append("\n")
        append(paragraph)
    }
    for (section in document.sections) {
        appendSectionText(section)
    }
}

private fun toCopyFeedback(result: Result<Unit, String>, copiedMessage: String): CopyFeedback =
    when (result) {
        is Result.Success -> CopyFeedback(copiedMessage, isError = false)
        is Result.Failure -> CopyFeedback(result.error, isError = true)
    }

@StringRes
private fun filterLabelRes(category: DataPolicyCategory?): Int = when (category) {
    null -> R.string.data_policy_filter_all
    DataPolicyCategory.Local -> R.string.data_policy_filter_local
    DataPolicyCategory.External -> R.string.data_policy_filter_external
    DataPolicyCategory.Security -> R.string.data_policy_filter_security
    DataPolicyCategory.Contact -> R.string.data_policy_filter_contact
}

@Composable
private fun badgeColors(category: DataPolicyCategory): Pair<Color, Color> = when (category) {
    DataPolicyCategory.Local -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
    DataPolicyCategory.External -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    DataPolicyCategory.Security, DataPolicyCategory.Contact ->
        MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
}

@Composable
fun DataPolicyScreen(model: DataPolicyViewModel = koinViewModel()) {
    val state by model.state.collectAsState()

    SettingsPage(SettingsDestination.DataPolicy(), loading = state is DataPolicyUiState.Loading) {
        when (val current = state) {
            DataPolicyUiState.Loading -> Unit
            is DataPolicyUiState.Failed -> {
                Text(current.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
            }
            is DataPolicyUiState.Loaded -> {
                DataPolicyLoaded(
                    document = current.document,
                    copyToClipboard = model::copyToClipboard,
                )
            }
        }
    }
}

@Composable
private fun DataPolicyLoaded(
    document: DataPolicyDocument,
    copyToClipboard: suspend (String) -> Result<Unit, String>,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val plainText = remember(document, resources) { formatPlainTextPolicy(document, resources) }
    val copiedMessage = stringResource(R.string.data_policy_copied)
    val copyVersion = remember { mutableIntStateOf(0) }
    var selectedCategory by rememberSaveable { mutableStateOf<DataPolicyCategory?>(null) }
    var showFullText by rememberSaveable { mutableStateOf(false) }
    var copyFeedback by remember { mutableStateOf<CopyFeedback?>(null) }

    val copyPolicy: suspend () -> CopyFeedback = {
        toCopyFeedback(copyToClipboard(plainText), copiedMessage)
    }

    DataPolicyContent(
        document = document,
        selectedCategory = selectedCategory,
        copyFeedback = copyFeedback,
        onSelectCategory = { selectedCategory = it },
        onOpenFullText = { showFullText = true },
        onCopyPolicy = {
            val version = copyVersion.intValue + 1
            copyVersion.intValue = version
            scope.launch {
                val result = copyPolicy()
                if (copyVersion.intValue == version) copyFeedback = result
            }
        },
    )
    if (showFullText) {
        DataPolicyPlainTextModal(
            text = plainText,
            copyPolicy = copyPolicy,
            onDismiss = { showFullText = false },
        )
    }
}

@Composable
private fun DataPolicyContent(
    document: DataPolicyDocument,
    selectedCategory: DataPolicyCategory?,
    copyFeedback: CopyFeedback?,
    onSelectCategory: (DataPolicyCategory?) -> Unit,
    onOpenFullText: () -> Unit,
    onCopyPolicy: () -> Unit,
) {
    val visibleSections = remember(document, selectedCategory) { filterPolicySections(document, selectedCategory) }
    val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp + navigationBottom),
    ) {
        item(key = "summary") { DataPolicySummaryCard(document.shortVersion) }
        item(key = "filters") { DataPolicyFilterChips(selectedCategory, onSelectCategory) }
        items(visibleSections, key = { it.id }) { section -> DataPolicySectionCard(section) }
        item(key = "actions") { DataPolicyActions(copyFeedback, onOpenFullText, onCopyPolicy) }
        item(key = "footer") {
            Text(
                stringResource(R.string.data_policy_footer, document.effectiveDate, BuildConfig.APP_NAME),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun DataPolicySummaryCard(paragraphs: List<String>) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (paragraph in paragraphs) Text(paragraph, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun DataPolicyFilterChips(
    selectedCategory: DataPolicyCategory?,
    onSelect: (DataPolicyCategory?) -> Unit,
) {
    val filters = listOf(null) + DataPolicyCategory.entries
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (category in filters) {
            FilterChip(
                selected = category == selectedCategory,
                onClick = { onSelect(category) },
                label = { Text(stringResource(filterLabelRes(category))) },
            )
        }
    }
}

@Composable
private fun DataPolicySectionCard(section: DataPolicySection) {
    val (badgeBackground, badgeForeground) = badgeColors(section.category)
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(section.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                Surface(shape = RoundedCornerShape(999.dp), color = badgeBackground, contentColor = badgeForeground) {
                    Text(section.badge, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (entry in section.items) DataPolicyEntryRow(entry)
            }
        }
    }
}

@Composable
private fun DataPolicyEntryRow(entry: DataPolicyEntry) {
    val labelStyle = SpanStyle(fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        Box(modifier = Modifier.padding(top = 7.dp).size(6.dp).background(MaterialTheme.colorScheme.outline, CircleShape))
        Text(
            text = buildAnnotatedString {
                withStyle(labelStyle) {
                    append(entry.label)
                    append(".")
                }
                append(" ")
                append(entry.text)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DataPolicyActions(
    feedback: CopyFeedback?,
    onOpenFullText: () -> Unit,
    onCopyPolicy: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppOutlinedButton(onClick = onOpenFullText) { Text(stringResource(R.string.data_policy_full_plain_text)) }
            AppOutlinedButton(onClick = onCopyPolicy) { Text(stringResource(R.string.data_policy_copy_policy)) }
        }
        CopyFeedbackText(feedback)
    }
}

@Composable
private fun CopyFeedbackText(feedback: CopyFeedback?) {
    if (feedback == null) return
    Text(
        feedback.message,
        style = MaterialTheme.typography.bodySmall,
        color = if (feedback.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun DataPolicyPlainTextModal(
    text: String,
    copyPolicy: suspend () -> CopyFeedback,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val copyVersion = remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<CopyFeedback?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.data_policy_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CopyFeedbackText(feedback)
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    val version = copyVersion.intValue + 1
                    copyVersion.intValue = version
                    scope.launch {
                        val result = copyPolicy()
                        if (copyVersion.intValue == version) feedback = result
                    }
                },
            ) {
                Text(stringResource(R.string.common_copy))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } },
    )
}
