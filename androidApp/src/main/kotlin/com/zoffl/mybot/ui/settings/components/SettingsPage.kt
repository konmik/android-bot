package com.zoffl.mybot.ui.settings.components

import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.LoadingLayer
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.ui.settings.SettingsDestination

private fun settingsDestinationTitle(destination: SettingsDestination): String = when (destination) {
    is SettingsDestination.Home -> "Settings"
    is SettingsDestination.Providers -> "Providers and models"
    is SettingsDestination.DefaultModel -> "Default model"
    is SettingsDestination.Search -> "Web search"
    is SettingsDestination.SearchCatalogue -> "Add search engine"
    is SettingsDestination.SearchEditor -> if (destination.adding) "Add search engine" else "Edit search engine"
    is SettingsDestination.DeviceControl -> "Device control"
    is SettingsDestination.ScreenCredential -> "Screen unlock"
    is SettingsDestination.BackupConnection -> "Connection"
    is SettingsDestination.AppInformation -> "App information"
    is SettingsDestination.Licenses -> "Open-source licenses"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPage(displayedPage: SettingsDestination, backEnabled: Boolean = true, loading: Boolean = false, content: @Composable () -> Unit) {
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
            val colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
                scrolledContainerColor = MaterialTheme.colorScheme.background)
            if (displayedPage == SettingsDestination.Home()) {
                MaterialTheme(typography = MaterialTheme.typography.copy(
                    headlineMedium = MaterialTheme.typography.headlineMedium.copy(fontSize = 36.sp))) {
                    LargeTopAppBar(
                        title = { Text(settingsDestinationTitle(displayedPage)) },
                        navigationIcon = navigationIcon,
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
                        expandedHeight = 152.dp,
                        colors = colors,
                        scrollBehavior = scrollBehavior,
                    )
                }
            } else {
                TopAppBar(
                    title = { Text(settingsDestinationTitle(displayedPage), fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = navigationIcon,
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
            LoadingLayer(loading, Modifier.fillMaxWidth().align(Alignment.TopCenter))
        }
    }
}
