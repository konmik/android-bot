package com.zoffl.mybot.app

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Bundle
import com.zoffl.mybot.app.gateway.pi.PiServiceConnection
import com.zoffl.mybot.app.stateful.ProjectStore
import com.zoffl.mybot.app.stateful.ProjectsState
import com.zoffl.mybot.app.ui.projects.ProjectsViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import org.koin.mp.KoinPlatform
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MainActivityTest {
    private val connection = mockk<PiServiceConnection>(relaxed = true)

    @Before
    fun setUp() {
        val projects = MutableStateFlow<ProjectsState>(ProjectsState.Ready(emptyList()))
        val store = mockk<ProjectStore> {
            every { state } returns projects
        }
        startKoin {
            modules(
                module {
                    viewModelOf(::ProjectsViewModel)
                },
            )
        }
        KoinPlatform.getKoin().declare(store)
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun requestsNotificationPermissionOnInitialLaunchWhenDenied() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val controller = ActivityController.of(MainActivity(connection), Intent()).create()
        val request = shadowOf(controller.get()).lastRequestedPermission

        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions.toList())
        controller.destroy()
    }

    @Test
    fun publishesActivityVisibilityToThePiServiceConnection() {
        val controller = ActivityController.of(MainActivity(connection), Intent()).create().start().resume()
        verify(exactly = 1) { connection.setAppVisible(true) }
        controller.pause().stop()
        verify(exactly = 1) { connection.setAppVisible(false) }
        controller.start().resume()
        verify(exactly = 2) { connection.setAppVisible(true) }
        controller.pause().stop().destroy()
    }

    @Test
    fun skipsNotificationPermissionRequestWhenAlreadyGrantedOrRecreated() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val grantedController = ActivityController.of(MainActivity(connection), Intent()).create()
        assertNull(shadowOf(grantedController.get()).lastRequestedPermission)
        grantedController.destroy()

        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val recreatedController = ActivityController.of(MainActivity(connection), Intent()).create(Bundle())
        assertNull(shadowOf(recreatedController.get()).lastRequestedPermission)
        recreatedController.destroy()
    }
}
