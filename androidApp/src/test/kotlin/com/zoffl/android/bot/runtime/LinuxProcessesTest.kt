package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.content.pm.ApplicationInfo
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.gateway.runtime.CommandOutput
import com.zoffl.android.bot.gateway.runtime.LinuxProcessId
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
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
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val installer = mockk<AgentInstaller> { coEvery { prepare() } returns Result.Success(root) }
        val groups = mockk<AndroidProcessGroups>()
        val processes = LinuxProcesses(app, storage, installer, groups, mockDispatchers(dispatcher))

        val error = processes.runShell("/workspace", "echo hi", "owner-1", DisplayPolicy.PhysicalAllowed).assertFailure()

        assertEquals("Device control has not started.", error)
        coVerify(exactly = 0) { groups.open(any(), any(), any()) }
    }

    @Test
    fun failsWhenSocketPathIsBlockedByDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = File(temporary.root, "rootfs").apply { check(mkdirs()) }
        val nativeDir = File(temporary.root, "native").apply { check(mkdirs()) }
        val app = mockApplication(temporary.root, nativeDir)
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        check(storage.deviceControlSocketFile().mkdirs())
        val installer = mockk<AgentInstaller> { coEvery { prepare() } returns Result.Success(root) }
        val groups = mockk<AndroidProcessGroups>()
        val processes = LinuxProcesses(app, storage, installer, groups, mockDispatchers(dispatcher))

        val error = processes.runShell("/workspace", "echo hi", "owner-1", DisplayPolicy.PhysicalAllowed).assertFailure()

        assertEquals("Device control has not started.", error)
        coVerify(exactly = 0) { groups.open(any(), any(), any()) }
    }

    @Test
    fun mountsDeviceControlDirectoryAndSetsSocketEnvironment() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = File(temporary.root, "rootfs").apply { check(mkdirs()) }
        val nativeDir = File(temporary.root, "native").apply { check(mkdirs()) }
        val app = mockApplication(temporary.root, nativeDir)
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        check(storage.deviceControlDirectory().mkdirs())
        check(storage.deviceControlSocketFile().createNewFile())
        val installer = mockk<AgentInstaller> { coEvery { prepare() } returns Result.Success(root) }
        val arguments = slot<List<String>>()
        val environment = slot<Map<String, String>>()
        val expectedId = LinuxProcessId(UUID.randomUUID())
        val expectedOutput = CommandOutput(0, "hi", "")
        val groups = mockk<AndroidProcessGroups> {
            coEvery { open(capture(arguments), capture(environment), false) } returns Result.Success(expectedId)
            coEvery { start(expectedId, true) } returns Result.Success(Unit)
            coEvery { collect(expectedId, any()) } returns Result.Success(expectedOutput)
            coEvery { release(expectedId) } returns Result.Success(Unit)
        }
        val processes = LinuxProcesses(app, storage, installer, groups, mockDispatchers(dispatcher))

        val actualOutput = processes.runShell("/workspace", "echo hi", "owner-1", DisplayPolicy.PhysicalAllowed).assertSuccess()

        assertEquals(expectedOutput, actualOutput)
        assertTrue(arguments.captured.contains("${storage.deviceControlDirectory().absolutePath}:/device-control"))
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
