package com.zoffl.android.bot.ui.settings.components

import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.TopBarLoadingSlot
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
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
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.annotation.StringRes
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.settings.SettingsDestination

private val fixedDestinationTitles = mapOf(
    SettingsDestination.Home::class to R.string.settings_title,
    SettingsDestination.Providers::class to R.string.settings_providers_title,
    SettingsDestination.DefaultModel::class to R.string.settings_default_model_title,
    SettingsDestination.Search::class to R.string.settings_web_search_title,
    SettingsDestination.SearchCatalogue::class to R.string.settings_add_search_engine_title,
    SettingsDestination.DeviceControl::class to R.string.settings_device_control_title,
    SettingsDestination.ScreenCredential::class to R.string.settings_screen_unlock_title,
    SettingsDestination.Schedule::class to R.string.settings_schedule_title,
    SettingsDestination.ScheduleHistory::class to R.string.settings_schedule_history_title,
    SettingsDestination.BackupConnection::class to R.string.settings_connection_title,
    SettingsDestination.AppInformation::class to R.string.settings_app_information_title,
    SettingsDestination.DataPolicy::class to R.string.settings_data_policy_title,
    SettingsDestination.Licenses::class to R.string.settings_licenses_title,
)

private val ownScrollDestinations = setOf(
    SettingsDestination.DefaultModel::class,
    SettingsDestination.Search::class,
    SettingsDestination.SearchCatalogue::class,
    SettingsDestination.Schedule::class,
    SettingsDestination.ScheduleHistory::class,
    SettingsDestination.DataPolicy::class,
    SettingsDestination.Licenses::class,
)

@StringRes
private fun settingsDestinationTitleRes(destination: SettingsDestination): Int? =
    if (destination is SettingsDestination.SearchEditor) searchEditorTitleRes(destination.adding)
    else fixedDestinationTitles[destination::class]

@StringRes
private fun searchEditorTitleRes(adding: Boolean): Int =
    if (adding) R.string.settings_add_search_engine_title else R.string.settings_edit_search_engine_title

@Composable
private fun settingsDestinationTitle(destination: SettingsDestination): String =
    settingsDestinationTitleRes(destination)?.let { stringResource(it) }.orEmpty()

private fun settingsPageBottomPadding(displayedPage: SettingsDestination) =
    if (displayedPage is SettingsDestination.BackupConnection) 12.dp else 24.dp

private fun usesExitUntilCollapsedScroll(displayedPage: SettingsDestination): Boolean =
    displayedPage == SettingsDestination.Home() || displayedPage == SettingsDestination.ScreenCredential()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPage(
    displayedPage: SettingsDestination,
    backEnabled: Boolean = true,
    loading: Boolean = false,
    loadingLabel: String = stringResource(R.string.common_loading),
    loadingTestTag: String = "loading-layer",
    content: @Composable () -> Unit,
) {
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    val back = { dispatcher.onBackPressed() }
    val scrollState = rememberScrollState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val screenCredential = displayedPage == SettingsDestination.ScreenCredential()
    val bottomPadding = settingsPageBottomPadding(displayedPage)
    val imeVisible = screenCredential && WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding().then(
            if (usesExitUntilCollapsedScroll(displayedPage)) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier,
        ),
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            val navigationIcon: @Composable () -> Unit = {
                AppIconButton(onClick = back, enabled = backEnabled) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back))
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
        val ownScroll = displayedPage::class in ownScrollDestinations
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
                    .then(if (ownScroll) Modifier else Modifier.verticalScroll(scrollState).navigationBarsPadding())
                    .padding(horizontal = 16.dp)
                    .padding(top = 16.dp, bottom = if (ownScroll) 0.dp else bottomPadding),
                    verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    content()
                }
            }
        }
    }
}
