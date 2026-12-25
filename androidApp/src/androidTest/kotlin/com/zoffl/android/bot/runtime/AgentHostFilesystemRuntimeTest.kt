package com.zoffl.android.bot.runtime

import android.Manifest
import android.content.pm.PackageManager
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.testDeviceSocketServer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        testDeviceSocketServer().status().assertSuccess()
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
            device.unregister(owner)
            assertTrue(directory.deleteRecursively())
        }
    }

    @Test
    fun linuxProcessesReadAndWriteAndroidDownloadsThroughHost(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val permissions = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue(Manifest.permission.MANAGE_EXTERNAL_STORAGE in permissions)
        val permissionResult = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(
            "appops set --uid ${app.packageName} MANAGE_EXTERNAL_STORAGE allow",
        )).bufferedReader().use { it.readText() }
        assertTrue(permissionResult, Environment.isExternalStorageManager())
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).canonicalFile
        assertTrue(downloads.isDirectory)
        val file = File(downloads, "com.zoffl.android.bot-host-test-${UUID.randomUUID()}.txt")
        assertFalse(file.exists())
        val guestFile = JsonPrimitive("/host${file.absolutePath}").toString()
        val dependencies = GlobalContext.get()
        val storage = dependencies.get<AgentStorage>()
        val device = dependencies.get<AndroidDeviceControl>()
        val launcher = dependencies.get<LinuxProcesses>()
        testDeviceSocketServer().status().assertSuccess()
        val owner = device.register(DisplayPolicy.VirtualOnly)
        val session = UUID.randomUUID().toString()


        suspend fun run(script: String): String =
            runGuestCommand(launcher, "/workspace", owner, nodeCommand(script, session), 30_000)

        try {
            assertEquals("linux-created-and-read", run("""
                import assert from 'node:assert/strict';
                import fs from 'node:fs';
                const uid = fs.readFileSync('/host/proc/self/status', 'utf8').match(/^Uid:\s+(\d+)/m);
                assert.equal(Number(uid?.[1]), ${AndroidProcess.myUid()});
                assert.ok(fs.readFileSync('/opt/com.zoffl.android.bot/workspace/AGENTS.md', 'utf8').includes('Access the host file system through the `/host` mount only when the user explicitly asks you to.'));
                const file = $guestFile;
                fs.writeFileSync(file, 'created by Linux\n', { flag: 'wx' });
                fs.appendFileSync(file, 'appended by Linux\n');
                assert.equal(fs.readFileSync(file, 'utf8'), 'created by Linux\nappended by Linux\n');
                console.log('linux-created-and-read');
            """.trimIndent()))
            assertEquals("created by Linux\nappended by Linux\n", file.readText())
            file.appendText("appended by Android\n")
            assertEquals("linux-read-android-update-and-deleted", run("""
                import assert from 'node:assert/strict';
                import fs from 'node:fs';
                const file = $guestFile;
                assert.equal(fs.readFileSync(file, 'utf8'), 'created by Linux\nappended by Linux\nappended by Android\n');
                fs.unlinkSync(file);
                assert.equal(fs.existsSync(file), false);
                console.log('linux-read-android-update-and-deleted');
            """.trimIndent()))
            assertFalse(file.exists())
            println("PASS app-UID Linux and Android share read/write access to Downloads through /host")
        } finally {
            device.unregister(owner)
            assertEquals(downloads, file.canonicalFile.parentFile)
            if (file.exists()) assertTrue(file.delete())
            val directory = File(storage.sessionsDirectory(), session)
            assertEquals(storage.sessionsDirectory().canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }
}
