package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationSessionFactoryTest {
    @Test
    fun scheduledWorkersCannotAcquirePhysicalAccessFromTheirWorkingDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val policies = mutableMapOf<String, DisplayPolicy>()
        val directories = mutableMapOf<String, String?>()
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                policies[firstArg()] = arg(3)
                directories[firstArg()] = device.ownerContext(thirdArg()).assertSuccess().cwd
                Result.Failure("The external process is unavailable.")
            }
        }
        val store = mockk<ProjectStore> { coEvery { readInstructions(any()) } returns Result.Success(null) }
        val registry = ProjectSessionRegistry(host, device, store, mockDispatchers(dispatcher), ProjectLock(mockDispatchers()), AppVisibility(mockDispatchers(dispatcher)))
        val workspace = SessionLocation(UUID.randomUUID().toString(), "/workspace", ConversationOrigin.OpenChat)
        val locations = listOf(workspace) + listOf("/projects/calendar", "/other").map { cwd ->
            SessionLocation(UUID.randomUUID().toString(), cwd, ConversationOrigin.Bot)
        }
        for (location in locations) {
            val session = registry.resolve(location).assertSuccess()
            session.runScheduledTurn("Check calendar").assertFailure()
            assertEquals(DisplayPolicy.VirtualOnly, policies[location.id])
            assertEquals(location.cwd, directories[location.id])
        }
        val manual = registry.context(workspace.cwd).assertSuccess()
        try {
            manual.open().assertSuccess()
            runCurrent()
            assertEquals(DisplayPolicy.PhysicalAllowed, policies[workspace.id])
            assertEquals(workspace.cwd, directories[workspace.id])
        } finally {
            manual.unload().assertSuccess()
        }
    }
}
