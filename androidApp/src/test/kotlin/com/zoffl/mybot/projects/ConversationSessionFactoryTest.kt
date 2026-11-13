package com.zoffl.mybot.projects

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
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
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                policies[firstArg()] = device.displayPolicy(thirdArg()).assertSuccess()
                directories[firstArg()] = device.ownerContext(thirdArg()).assertSuccess().cwd
                Result.Failure("The external process is unavailable.")
            }
        }
        val factory = ConversationSessionFactory(host, device, dispatcher)
        for (cwd in listOf("/workspace", "/projects/calendar", "/other")) {
            val id = UUID.randomUUID().toString()
            val session = factory(SessionLocation(id, null, cwd, ConversationOrigin.Scheduled))
            try {
                runCurrent()
                assertEquals(DisplayPolicy.VirtualOnly, policies[id])
                assertEquals(cwd, directories[id])
            } finally {
                session.close()
                runCurrent()
                session.awaitClosed(id).assertSuccess()
            }
        }
        val id = UUID.randomUUID().toString()
        val manual = factory(SessionLocation(id, null, "/workspace", ConversationOrigin.OpenChat))
        try {
            runCurrent()
            assertEquals(DisplayPolicy.PhysicalAllowed, policies[id])
            assertEquals("/workspace", directories[id])
        } finally {
            manual.close()
            runCurrent()
            manual.awaitClosed(id).assertSuccess()
        }
    }
}
