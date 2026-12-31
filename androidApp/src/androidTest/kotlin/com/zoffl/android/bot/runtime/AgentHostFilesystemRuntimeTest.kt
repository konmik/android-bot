package com.zoffl.android.bot.runtime

import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.testDeviceSocketGateway
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentHostFilesystemRuntimeTest {
    @Test
    fun linuxShellInstallsAndRunsLocalDebianPackage(): Unit = runBlocking {
        val dependencies = GlobalContext.get()
        val storage = dependencies.get<AgentStorage>()
        val device = dependencies.get<AndroidDeviceControl>()
        val launcher = dependencies.get<LinuxProcesses>()
        val directory = File(storage.temporaryDirectory(), "debian-package-${UUID.randomUUID()}")
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = device.register(DisplayPolicy.VirtualOnly)

        try {
            assertTrue(directory.mkdirs())
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            assets.open("mybot-package-probe.deb").use { input ->
                File(directory, "probe.deb").outputStream().use { input.copyTo(it) }
            }
            val output = runGuestCommand(launcher, "/workspace", owner, $$"""
                set -eu
                cd -- '/tmp/$${directory.name}'
                mkdir -p root/var/lib/dpkg
                dpkg --root="$PWD/root" --log="$PWD/dpkg.log" -i probe.deb >&2
                dpkg-query --admindir="$PWD/root/var/lib/dpkg" -W -f='${Status}\n' mybot-package-probe
                root/usr/bin/mybot-package-probe
            """.trimIndent(), 30_000)
            assertEquals("install ok installed\npackage-ran", output)
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            device.unregister(owner)
            assertTrue(directory.deleteRecursively())
        }
    }
}
