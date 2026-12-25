package com.zoffl.android.bot.ui.main

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureMain
import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.fixtures.mockSearch
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.permissions.PermissionLaunchDecision
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.readiness.SetupPartial
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.ui.readyProvider
import com.zoffl.android.bot.ui.readySearch
import io.mockk.coEvery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionGrantTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val access = MutableStateFlow(AppPermissionState(AppPermission.entries.toList()))
    private val permissions = mockPermissions(access).also { owner ->
        coEvery { owner.requested(any()) } coAnswers {
            access.value = access.value.copy(requested = access.value.requested + firstArg<AppPermission>())
        }
    }
    private val search = mockSearch(MutableStateFlow(readySearch()))
    private val readiness = fixtureReadiness(
        MutableStateFlow(readyProvider()),
        MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())),
        MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))),
        search.state,
        dispatcher,
        permissions,
    )

    @Before fun prepare() = Dispatchers.setMain(dispatcher)
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open() = fixtureMain(MutableStateFlow(ProjectsState()), readiness, permissions).also { store.put("main", it) }

    @Test fun requestsEveryMissingPermissionOnceAndContinuesAfterDenial() = runTest(dispatcher) {
        val model = open()
        val expectedOrder = listOf(
            AppPermission.Notifications,
            AppPermission.Microphone,
            AppPermission.LocalNetwork,
            AppPermission.ExactAlarms,
            AppPermission.AllFilesAccess,
        )
        val requestedOrder = mutableListOf<AppPermission>()
        var decision = model.startPermissionGrant(emptySet())
        while (decision != null) {
            requestedOrder += when (decision) {
                is PermissionLaunchDecision.Runtime -> decision.permission
                is PermissionLaunchDecision.Settings -> decision.permission
                is PermissionLaunchDecision.AppDetails -> decision.permission
            }
            decision = model.continuePermissionGrant(emptySet())
        }
        runCurrent()
        assertEquals(expectedOrder, requestedOrder)
        assertEquals(expectedOrder, access.value.missing)
        assertEquals(expectedOrder.toSet(), access.value.requested)
        assertEquals(PermissionGrantUiState.Idle, assertIs<MainUiState.Setup>(model.state.value).permissionGrant)
        assertIs<SetupPartial>(readiness.state.value)
    }

    @Test fun actualGrantsUnblockSetupAndSkipPermissionsGrantedElsewhere() = runTest(dispatcher) {
        val model = open()
        assertIs<MainUiState.Setup>(model.state.value)
        assertIs<PermissionLaunchDecision.Runtime>(model.startPermissionGrant(emptySet()))
        access.value = AppPermissionState(listOf(AppPermission.ExactAlarms))
        runCurrent()
        assertIs<PermissionLaunchDecision.Settings>(model.continuePermissionGrant(emptySet()))
        access.value = AppPermissionState(emptyList())
        runCurrent()
        assertEquals(null, model.continuePermissionGrant(emptySet()))
        assertIs<MainUiState.Ready>(model.state.value)
        assertIs<SetupReady>(readiness.state.value)
        access.value = AppPermissionState(listOf(AppPermission.Microphone))
        runCurrent()
        assertIs<MainUiState.Setup>(model.state.value)
        assertIs<SetupPartial>(readiness.state.value)
    }
}
