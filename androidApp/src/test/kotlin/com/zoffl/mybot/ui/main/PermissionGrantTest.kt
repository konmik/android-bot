package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureMain
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.fixtures.mockSearch
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch
import io.mockk.every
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionGrantTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val access = MutableStateFlow(AppPermissionState(AppPermission.entries.toList()))
    private val permissions = mockPermissions(access).also { owner ->
        every { owner.requested(any()) } answers {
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
        val missing = model.refreshPermissions()
        var grant = nextPermissionGrant(missing, missing)
        val expectedOrder = listOf(
            AppPermission.Notifications,
            AppPermission.Microphone,
            AppPermission.LocalNetwork,
            AppPermission.ExactAlarms,
            AppPermission.AllFilesAccess,
        )
        for (permission in expectedOrder) {
            val launch = assertIs<PermissionGrant.Launch>(grant)
            assertEquals(permission, launch.permission)
            model.markPermissionRequested(permission)
            runCurrent()
            grant = nextPermissionGrant(launch.remaining, model.refreshPermissions())
        }
        assertEquals(PermissionGrant.Idle, grant)
        assertEquals(expectedOrder, model.state.value.permissions.missing)
        assertEquals(expectedOrder.toSet(), model.state.value.permissions.requested)
        assertFalse(readiness.canProceed())
    }

    @Test fun actualGrantsUnblockSetupAndSkipPermissionsGrantedElsewhere() = runTest(dispatcher) {
        val model = open()
        assertIs<SetupPartial>(model.state.value.setup)
        val missing = model.refreshPermissions()
        val first = assertIs<PermissionGrant.Launch>(nextPermissionGrant(missing, missing))
        model.markPermissionRequested(first.permission)
        access.value = AppPermissionState(listOf(AppPermission.ExactAlarms))
        val second = assertIs<PermissionGrant.Launch>(nextPermissionGrant(first.remaining, model.refreshPermissions()))
        assertEquals(AppPermission.ExactAlarms, second.permission)
        model.markPermissionRequested(second.permission)
        access.value = AppPermissionState(emptyList())
        assertEquals(PermissionGrant.Idle, nextPermissionGrant(second.remaining, model.refreshPermissions()))
        runCurrent()
        assertIs<SetupReady>(model.state.value.setup)
        assertTrue(readiness.canProceed())
        access.value = AppPermissionState(listOf(AppPermission.Microphone))
        runCurrent()
        assertIs<SetupPartial>(model.state.value.setup)
        assertFalse(readiness.canProceed())
    }
}
