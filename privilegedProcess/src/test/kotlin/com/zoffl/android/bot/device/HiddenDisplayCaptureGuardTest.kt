package com.zoffl.android.bot.device

import android.content.ComponentName
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenCaptureResult
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.ResolvedLaunchActivity
import com.zoffl.android.bot.gateway.device.RunningTaskSummary
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37])
class HiddenDisplayCaptureGuardTest {
    private val component = ComponentName("com.example.hidden", "com.example.hidden.MainActivity")
    private val virtualGeom = HiddenDisplayGeometry(42, 0, 720, 1280)

    @Test
    fun reportsTakeoverWhenVirtualDisplayBecomesUnavailableDuringCapture() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        var runningTasks = listOf(RunningTaskSummary(41, 42, component))
        val tasks = mockTasks { runningTasks }
        val gateway = mockGateway()
        coEvery { gateway.captureHiddenFrame(42) } answers {
            runningTasks = listOf(RunningTaskSummary(41, 0, component))
            Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        }
        val session = HiddenDisplaySession(tasks, gateway, mockShell(), dispatchers)
        try {
            val launched = session.launchOnVirtualDisplay("owner", IntentLaunchSpec(component = component.flattenToString())).assertSuccess()
            val error = session.captureDisplay("owner", launched.generation, true).assertFailure()
            assertEquals("user_takeover", error.code)
        } finally {
            session.close()
        }
    }

    @Test
    fun keepsDisplayUnavailableWhenTargetGuardSucceedsOrTargetIsPhysical() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val runningTasks = listOf(RunningTaskSummary(41, 42, component))
        val tasks = mockTasks { runningTasks }
        val gateway = mockGateway()
        coEvery { gateway.captureHiddenFrame(42) } returns Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        coEvery { gateway.capturePhysicalDisplay(0) } returns Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
        val session = HiddenDisplaySession(tasks, gateway, mockShell(), dispatchers)
        try {
            val launched = session.launchOnVirtualDisplay("owner", IntentLaunchSpec(component = component.flattenToString())).assertSuccess()
            assertEquals("display_unavailable", session.captureDisplay("owner", launched.generation, true).assertFailure().code)
            assertEquals("display_unavailable", session.captureDisplay("other", null, false).assertFailure().code)
        } finally {
            session.close()
        }
    }

    @Test
    fun rejectsCaptureWhenSessionClosesOrOwnerChangesDuringSuspension() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val runningTasks = listOf(RunningTaskSummary(41, 42, component))
        val tasks = mockTasks { runningTasks }
        val gateway = mockGateway()
        val session = HiddenDisplaySession(tasks, gateway, mockShell(), dispatchers)
        coEvery { gateway.captureHiddenFrame(42) } coAnswers {
            session.releaseOwner("owner")
            Result.Success(HiddenCaptureResult(virtualGeom, 720, 1280, "abc"))
        }
        try {
            val launched = session.launchOnVirtualDisplay("owner", IntentLaunchSpec(component = component.flattenToString())).assertSuccess()
            assertEquals("hidden_target_required", session.captureDisplay("owner", launched.generation, true).assertFailure().code)
        } finally {
            session.close()
        }
    }

    private fun mockTasks(tasksProvider: () -> List<RunningTaskSummary>): HiddenTasks = mockk(relaxed = true) {
        coEvery { resolveActivity(any()) } returns Result.Success(
            ResolvedLaunchActivity(component, component.packageName, false, true, "intent:#Intent;end", "intent:#Intent;end"),
        )
        coEvery { listRunningTasks() } answers { Result.Success(tasksProvider()) }
        coEvery { resolveTaskAffinities(any()) } answers {
            firstArg<List<RunningTaskSummary>>().associate { it.taskId to component.packageName }
        }
        coEvery { removeTasksOnDisplay(any()) } returns Result.Success(Unit)
        coEvery { moveTaskToFront(any(), any()) } returns Result.Success(Unit)
        coEvery { startActivity(any(), any(), any()) } returns Result.Success(Unit)
    }

    private fun mockGateway(): HiddenVirtualDisplayGateway = mockk(relaxed = true) {
        coEvery { ensureDisplay() } returns Result.Success(42)
        coEvery { hasFreshFrame(42) } returns true
        coEvery { readGeometry(42) } returns Result.Success(virtualGeom)
    }

    private fun mockShell(): HiddenShell = mockk {
        coEvery { run(*anyVararg()) } returns Result.Success("")
    }
}
