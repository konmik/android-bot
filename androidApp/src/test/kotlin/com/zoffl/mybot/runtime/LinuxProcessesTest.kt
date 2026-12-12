package com.zoffl.mybot.runtime

import android.app.Application
import android.content.pm.ApplicationInfo
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.File
import java.util.UUID
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxProcessesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun failsWhenDeviceControlSocketHasNotStarted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = File(temporary.root, "rootfs").apply { check(mkdirs()) }
        val nativeDir = File(temporary.root, "native").apply { check(mkdirs()) }
        val app = mockApplication(temporary.root, nativeDir)
        val storage = AgentStorage(app)
        val installer = mockk<AgentInstaller> { coEvery { prepare() } returns Result.Success(root) }
        val device = mockk<AndroidDeviceControl> { every { displayPolicy("owner-1") } returns Result.Success(DisplayPolicy.PhysicalAllowed) }
        val groups = mockk<AndroidProcessGroups>()
        val processes = LinuxProcesses(app, storage, installer, device, groups, dispatcher)

        val error = processes.prepareShell("/workspace", "echo hi", "owner-1").assertFailure()

        assertEquals("Device control has not started.", error)
        coVerify(exactly = 0) { groups.open(any(), any(), any()) }
    }

    @Test
    fun failsWhenSocketPathIsBlockedByDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = File(temporary.root, "rootfs").apply { check(mkdirs()) }
        val nativeDir = File(temporary.root, "native").apply { check(mkdirs()) }
        val app = mockApplication(temporary.root, nativeDir)
        val storage = AgentStorage(app)
        check(storage.deviceControlSocket.mkdirs())
        val installer = mockk<AgentInstaller> { coEvery { prepare() } returns Result.Success(root) }
        val device = mockk<AndroidDeviceControl> { every { displayPolicy("owner-1") } returns Result.Success(DisplayPolicy.PhysicalAllowed) }
        val groups = mockk<AndroidProcessGroups>()
        val processes = LinuxProcesses(app, storage, installer, device, groups, dispatcher)

        val error = processes.prepareShell("/workspace", "echo hi", "owner-1").assertFailure()

        assertEquals("Device control has not started.", error)
        coVerify(exactly = 0) { groups.open(any(), any(), any()) }
    }

    @Test
    fun mountsDeviceControlDirectoryAndSetsSocketEnvironment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = File(temporary.root, "rootfs").apply { check(mkdirs()) }
        val nativeDir = File(temporary.root, "native").apply { check(mkdirs()) }
        val app = mockApplication(temporary.root, nativeDir)
        val storage = AgentStorage(app)
        check(storage.deviceControl.mkdirs())
        check(storage.deviceControlSocket.createNewFile())
        val installer = mockk<AgentInstaller> { coEvery { prepare() } returns Result.Success(root) }
        val device = mockk<AndroidDeviceControl> { every { displayPolicy("owner-1") } returns Result.Success(DisplayPolicy.PhysicalAllowed) }
        val arguments = slot<List<String>>()
        val environment = slot<Map<String, String>>()
        val expectedId = LinuxProcessId(UUID.randomUUID())
        val groups = mockk<AndroidProcessGroups> {
            coEvery { open(capture(arguments), capture(environment), false) } returns Result.Success(expectedId)
        }
        val processes = LinuxProcesses(app, storage, installer, device, groups, dispatcher)

        val actualId = processes.prepareShell("/workspace", "echo hi", "owner-1").assertSuccess()

        assertEquals(expectedId, actualId)
        assertTrue(arguments.captured.contains("${storage.deviceControl.absolutePath}:/device-control"))
        assertEquals("/device-control/control.sock", environment.captured["PHONE_SOCKET"])
        assertEquals("owner-1", environment.captured["PHONE_OWNER"])
        assertEquals(DisplayPolicy.PhysicalAllowed.name, environment.captured["PHONE_DISPLAY_POLICY"])
    }

    private fun mockApplication(files: File, nativeDir: File): Application {
        val info = ApplicationInfo().apply { nativeLibraryDir = nativeDir.absolutePath }
        return mockk {
            every { filesDir } returns files
            every { cacheDir } returns files
            every { applicationInfo } returns info
        }
    }
}
