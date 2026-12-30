package com.zoffl.android.bot.device

import android.view.Display
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenCaptureResult
import com.zoffl.android.bot.gateway.device.HiddenCommandAction
import com.zoffl.android.bot.gateway.device.HiddenDisplayDescription
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenDisplayLaunch
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InstalledApp
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.service.device.HiddenAppCommandExecutor
import com.zoffl.android.bot.service.device.HiddenInputController
import com.zoffl.android.bot.service.device.HiddenTextInputController
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenAppCommandExecutorTest {
    private val tasks = mockk<HiddenTasks>()
    private val displays = mockk<HiddenDisplaySession>()
    private val input = mockk<HiddenInputController>()
    private val textInput = mockk<HiddenTextInputController>()
    private val installedApps = mockk<InstalledApps>()
    private val owners = HiddenAppOwners()
    private val executor = HiddenAppCommandExecutor(tasks, displays, input, textInput, installedApps, owners)

    @Test
    fun handlesPingBindPolicyAndUnregisteredOwner() = runTest {
        assertEquals(
            HiddenProtocolReply.SuccessEmpty("p1"),
            executor.execute(HiddenProtocolRequest.Command("p1", "", HiddenCommandAction.Ping), "com.pkg"),
        )

        val missingOwner = executor.execute(
            HiddenProtocolRequest.Command("c1", "", HiddenCommandAction.ReleaseOwner),
            "com.pkg",
        ) as HiddenProtocolReply.Failure
        assertEquals("adb_failed", missingOwner.error.code)

        val unregistered = executor.execute(
            HiddenProtocolRequest.Command("a1", "o1", HiddenCommandAction.QueryApps("")),
            "com.pkg",
        ) as HiddenProtocolReply.Failure
        assertEquals("invalid_owner", unregistered.error.code)

        assertEquals(
            HiddenProtocolReply.SuccessEmpty("b1"),
            executor.execute(
                HiddenProtocolRequest.Command("b1", "o1", HiddenCommandAction.BindOwner(DisplayPolicy.VirtualOnly)),
                "com.pkg",
            ),
        )
        val conflict = executor.execute(
            HiddenProtocolRequest.Command("b2", "o1", HiddenCommandAction.BindOwner(DisplayPolicy.PhysicalAllowed)),
            "com.pkg",
        ) as HiddenProtocolReply.Failure
        assertEquals("policy_denied", conflict.error.code)
    }

    @Test
    fun enforcesVirtualOnlyPolicyAndDelegatesOperations() = runTest {
        owners.bind("virt", DisplayPolicy.VirtualOnly)
        owners.bind("phys", DisplayPolicy.PhysicalAllowed)

        val deniedVisible = executor.execute(
            HiddenProtocolRequest.Command("v1", "virt", HiddenCommandAction.VisibleLaunch(Result.Success(IntentLaunchSpec(packageName = "com.app")))),
            "com.pkg",
        ) as HiddenProtocolReply.Failure
        assertEquals("policy_denied", deniedVisible.error.code)

        val deniedHome = executor.execute(
            HiddenProtocolRequest.Command("v2", "virt", HiddenCommandAction.Press(null, null, "home")),
            "com.pkg",
        ) as HiddenProtocolReply.Failure
        assertEquals("policy_denied", deniedHome.error.code)

        coEvery { input.press("virt", null, true, null, "back") } returns Result.Success(Unit)
        assertEquals(
            HiddenProtocolReply.Performed("v3"),
            executor.execute(HiddenProtocolRequest.Command("v3", "virt", HiddenCommandAction.Press(null, null, "back")), "com.pkg"),
        )

        val spec = IntentLaunchSpec(packageName = "com.demo")
        coEvery { tasks.startActivity(spec, Display.DEFAULT_DISPLAY, null) } returns Result.Success(Unit)
        coEvery { displays.releaseOwner("phys") } returns Unit
        assertEquals(
            HiddenProtocolReply.Performed("v4"),
            executor.execute(HiddenProtocolRequest.Command("v4", "phys", HiddenCommandAction.VisibleLaunch(Result.Success(spec))), "com.pkg"),
        )
        coVerify { displays.releaseOwner("phys") }

        val geom = HiddenDisplayGeometry(4, 0, 1080, 2400)
        val launch = HiddenDisplayLaunch(geom, 11, true, 2L)
        coEvery { displays.launchOnVirtualDisplay("virt", spec) } returns Result.Success(launch)
        assertEquals(
            HiddenProtocolReply.Launch("l1", launch),
            executor.execute(HiddenProtocolRequest.Command("l1", "virt", HiddenCommandAction.HiddenLaunch(Result.Success(spec))), "com.pkg"),
        )

        val desc = HiddenDisplayDescription(geom, 11)
        coEvery { displays.describeDisplay("virt", 2L, true) } returns Result.Success(desc)
        assertEquals(
            HiddenProtocolReply.Display("d1", desc),
            executor.execute(HiddenProtocolRequest.Command("d1", "virt", HiddenCommandAction.DescribeDisplay(2L)), "com.pkg"),
        )

        val cap = HiddenCaptureResult(geom, 540, 1200, "png")
        coEvery { displays.captureDisplay("virt", 2L, true) } returns Result.Success(cap)
        assertEquals(
            HiddenProtocolReply.Capture("c2", cap),
            executor.execute(HiddenProtocolRequest.Command("c2", "virt", HiddenCommandAction.CaptureDisplay(2L)), "com.pkg"),
        )

        val apps = listOf(InstalledApp("Demo", "com.demo", emptyList()))
        coEvery { installedApps.query("demo") } returns Result.Success(apps)
        assertEquals(
            HiddenProtocolReply.Apps("a2", apps),
            executor.execute(HiddenProtocolRequest.Command("a2", "virt", HiddenCommandAction.QueryApps("demo")), "com.pkg"),
        )

        val lease = HiddenInputLease("io", "lease", 99L)
        coEvery { textInput.typeText("virt", 2L, true, geom, lease, "hi", "com.pkg") } returns Result.Success(Unit)
        assertEquals(
            HiddenProtocolReply.Performed("t1"),
            executor.execute(
                HiddenProtocolRequest.Command("t1", "virt", HiddenCommandAction.TypeText(2L, geom, lease, "hi")),
                "com.pkg",
            ),
        )

        coEvery { textInput.performEditorAction("virt", 2L, true, geom, lease, "com.pkg") } returns Result.Failure(DeviceError("adb_failed", "err"))
        val editorFail = executor.execute(
            HiddenProtocolRequest.Command("e1", "virt", HiddenCommandAction.EditorAction(2L, geom, lease)),
            "com.pkg",
        ) as HiddenProtocolReply.Failure
        assertEquals("adb_failed", editorFail.error.code)
    }
}
