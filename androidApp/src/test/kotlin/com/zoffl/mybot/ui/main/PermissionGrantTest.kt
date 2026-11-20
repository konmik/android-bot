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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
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
    private val readiness = fixtureReadiness(MutableStateFlow(readyProvider()),
        MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())),
        MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))),
        search.state, dispatcher, permissions)

    @Before fun prepare() = Dispatchers.setMain(dispatcher)
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open() = fixtureMain(MutableStateFlow(ProjectsState()), readiness, search, permissions).also { store.put("main", it) }

    @Test fun requestsEveryMissingPermissionOnceAndContinuesAfterDenial() = runTest(dispatcher) {
        val model = open()
        model.grantPermissions()
        runCurrent()
        val expectedOrder = listOf(AppPermission.Notifications, AppPermission.Microphone,
            AppPermission.LocalNetwork, AppPermission.ExactAlarms, AppPermission.AllFilesAccess)
        for (permission in expectedOrder) {
            assertEquals(permission, assertIs<PermissionGrant.Launch>(model.state.value.grant).permission)
            model.permissionLaunched()
            runCurrent()
            assertEquals(permission, assertIs<PermissionGrant.AwaitingResult>(model.state.value.grant).permission)
            model.grantPermissions()
            runCurrent()
            assertIs<PermissionGrant.AwaitingResult>(model.state.value.grant)
            model.permissionFinished()
            runCurrent()
        }
        assertEquals(PermissionGrant.Idle, model.state.value.grant)
        assertEquals(expectedOrder, model.state.value.permissions.missing)
        assertFalse(readiness.canProceed())
    }

    @Test fun actualGrantsUnblockSetupAndSkipPermissionsGrantedElsewhere() = runTest(dispatcher) {
        val model = open()
        assertIs<SetupPartial>(model.state.value.setup)
        model.grantPermissions()
        runCurrent()
        model.permissionLaunched()
        access.value = AppPermissionState(listOf(AppPermission.ExactAlarms))
        model.permissionFinished()
        runCurrent()
        assertEquals(AppPermission.ExactAlarms, assertIs<PermissionGrant.Launch>(model.state.value.grant).permission)
        model.permissionLaunched()
        access.value = AppPermissionState(emptyList())
        model.permissionFinished()
        runCurrent()
        assertEquals(PermissionGrant.Idle, model.state.value.grant)
        assertIs<SetupReady>(model.state.value.setup)
        assertTrue(readiness.canProceed())
        access.value = AppPermissionState(listOf(AppPermission.Microphone))
        runCurrent()
        assertIs<SetupPartial>(model.state.value.setup)
        assertFalse(readiness.canProceed())
    }

    @Test fun requestingPermissionsWhileAwaitingAResultDoesNotRelaunchTheDialog() = runTest(dispatcher) {
        val model = open()
        model.grantPermissions()
        model.permissionLaunched()
        model.grantPermissions()
        runCurrent()
        assertIs<PermissionGrant.AwaitingResult>(model.state.value.grant)
        model.permissionLaunched()
        runCurrent()
        assertIs<PermissionGrant.AwaitingResult>(model.state.value.grant)
    }
}
