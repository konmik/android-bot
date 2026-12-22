package com.zoffl.mybot.ui.settings.components

import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.ui.settings.SettingsDestination

private val fixedDestinationTitles = mapOf(
    SettingsDestination.Home::class to "Settings",
    SettingsDestination.Providers::class to "Providers and models",
    SettingsDestination.DefaultModel::class to "Default model",
    SettingsDestination.Search::class to "Web search",
    SettingsDestination.SearchCatalogue::class to "Add search engine",
    SettingsDestination.DeviceControl::class to "Device control",
    SettingsDestination.ScreenCredential::class to "Screen unlock",
    SettingsDestination.BackupConnection::class to "Connection",
    SettingsDestination.AppInformation::class to "App information",
    SettingsDestination.Licenses::class to "Open-source licenses",
)

private fun settingsDestinationTitle(destination: SettingsDestination): String =
    if (destination is SettingsDestination.SearchEditor) searchEditorTitle(destination.adding)
    else fixedDestinationTitle(destination)

private fun searchEditorTitle(adding: Boolean): String =
    if (adding) "Add search engine" else "Edit search engine"

private fun fixedDestinationTitle(destination: SettingsDestination): String =
    fixedDestinationTitles[destination::class].orEmpty()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPage(
    displayedPage: SettingsDestination,
    backEnabled: Boolean = true,
    loading: Boolean = false,
    loadingLabel: String = "Loading",
    loadingTestTag: String = "loading-layer",
    content: @Composable () -> Unit,
) {
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val back = { dispatcher.onBackPressed() }
    val scrollState = rememberScrollState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val screenCredential = displayedPage == SettingsDestination.ScreenCredential()
    val bottomPadding = when (displayedPage) {
        is SettingsDestination.SearchCatalogue, is SettingsDestination.Licenses -> 0.dp
        is SettingsDestination.BackupConnection -> 12.dp
        else -> 24.dp
    }
    val imeVisible = screenCredential && WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding().then(
            if (displayedPage == SettingsDestination.Home() || screenCredential) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            val navigationIcon: @Composable () -> Unit = {
                AppIconButton(onClick = back, enabled = backEnabled) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                }
            }
            val actions: @Composable RowScope.() -> Unit = {
                TopBarLoadingSlot(loading, label = loadingLabel, testTag = loadingTestTag)
            }
            val colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                scrolledContainerColor = MaterialTheme.colorScheme.background)
            if (displayedPage == SettingsDestination.Home()) {
                MaterialTheme(typography = MaterialTheme.typography.copy(
                    headlineMedium = MaterialTheme.typography.headlineMedium.copy(fontSize = 36.sp))) {
                    LargeTopAppBar(
                        title = { Text(settingsDestinationTitle(displayedPage)) },
                        navigationIcon = navigationIcon,
                        actions = actions,
                        expandedHeight = 179.dp,
                        colors = colors,
                        scrollBehavior = scrollBehavior,
                    )
                }
            } else if (screenCredential) {
                MaterialTheme(typography = MaterialTheme.typography.copy(
                    headlineMedium = MaterialTheme.typography.headlineMedium.copy(fontSize = 34.sp))) {
                    LargeTopAppBar(
                        title = { Text(settingsDestinationTitle(displayedPage), modifier = Modifier.padding(start = 8.dp)) },
                        navigationIcon = navigationIcon,
                        actions = actions,
                        expandedHeight = 152.dp,
                        colors = colors,
                        scrollBehavior = scrollBehavior,
                    )
                }
            } else {
                TopAppBar(
                    title = { Text(settingsDestinationTitle(displayedPage), fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = navigationIcon,
                    actions = actions,
                    colors = colors,
                )
            }
        },
    ) { insets ->
        Box(
            Modifier.fillMaxSize().padding(insets).then(
                if (screenCredential) {
                    Modifier.onPlaced {
                        if (imeVisible && scrollBehavior.state.heightOffset != scrollBehavior.state.heightOffsetLimit) {
                            scrollBehavior.state.heightOffset = scrollBehavior.state.heightOffsetLimit
                        }
                    }
                } else Modifier,
            ),
        ) {
            if (screenCredential) {
                content()
            } else {
                Column(Modifier.fillMaxSize()
                    .then(if (displayedPage == SettingsDestination.DefaultModel() || displayedPage == SettingsDestination.Search() || displayedPage == SettingsDestination.SearchCatalogue() || displayedPage == SettingsDestination.Licenses()) Modifier else Modifier.verticalScroll(scrollState))
                    .padding(horizontal = 16.dp).padding(top = 16.dp, bottom = bottomPadding),
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    content()
                }
            }
        }
    }
}
