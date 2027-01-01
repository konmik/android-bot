package com.zoffl.android.bot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.SetupAppEvent
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.readiness.SetupReadiness
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.readiness.SetupStatus
import com.zoffl.android.bot.stateful.readiness.hasIncompleteSetup
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

sealed interface AppUiState {
    data object SetupRequired : AppUiState
    data object Ready : AppUiState
}

private fun appUiState(setup: SetupStatus): AppUiState =
    if (!setup.hasIncompleteSetup()) AppUiState.Ready else AppUiState.SetupRequired

class AppViewModel(
    readiness: SetupReadiness,
    settings: StoredWebSearch,
    permissions: AppPermissions,
    projects: ProjectChats,
    telemetry: TelemetrySettings,
    analytics: AppAnalytics,
) : ViewModel() {
    private val stateful: Stateful<AppUiState> = stateful(
        scope = viewModelScope,
        initial = appUiState(readiness.state.value),
        reduce = { appUiState(it) },
        combined = readiness.state,
    )
    val state: StateFlow<AppUiState> = stateful.state

    init {
        permissions.initialize()
        viewModelScope.launch { telemetry.load().handleFailure { log { it } } }
        viewModelScope.launch { settings.load().handleFailure { } }
        viewModelScope.launch { projects.initialize().handleFailure { } }
        viewModelScope.launch {
            readiness.state.first { it is SetupReady }
            analytics.logOnce(SetupAppEvent.SetupCompleted).handleFailure { log { it } }
        }
    }
}
