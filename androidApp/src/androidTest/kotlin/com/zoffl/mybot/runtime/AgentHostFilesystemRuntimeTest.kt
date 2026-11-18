package com.zoffl.mybot.runtime

import android.Manifest
import android.content.pm.PackageManager
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.testDeviceSocketServer
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentHostFilesystemRuntimeTest {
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
        val file = File(downloads, "mybot-host-test-${UUID.randomUUID()}.txt")
        assertFalse(file.exists())
        val guestFile = JsonPrimitive("/host${file.absolutePath}").toString()
        val dependencies = GlobalContext.get()
        val storage = dependencies.get<AgentStorage>()
        val device = dependencies.get<AndroidDeviceControl>()
        val launcher = dependencies.get<AgentProcessLauncher>()
        testDeviceSocketServer().directory().assertSuccess()
        val owner = device.register(DisplayPolicy.VirtualOnly)
        val session = UUID.randomUUID().toString()
        var process: Process? = null

        suspend fun run(script: String): String {
            val running = launcher.launch(null, session, owner, "/workspace",
                listOf("/usr/local/bin/node", "--input-type=module", "--eval", script)).assertSuccess()
            process = running
            return coroutineScope {
                val output = async(Dispatchers.IO) { running.inputStream.bufferedReader().use { it.readText() } }
                val errors = async(Dispatchers.IO) { running.errorStream.bufferedReader().use { it.readText() } }
                val exited = withContext(Dispatchers.IO) { running.waitFor(30, TimeUnit.SECONDS) }
                if (!exited) stopAgentProcess(running).assertSuccess()
                val stdout = output.await()
                val stderr = errors.await()
                assertTrue("Linux host access timed out: $stderr", exited)
                assertEquals("$stdout\n$stderr", 0, running.exitValue())
                process = null
                stdout.trim()
            }
        }

        try {
            assertEquals("linux-created-and-read", run("""
                import assert from 'node:assert/strict';
                import fs from 'node:fs';
                const uid = fs.readFileSync('/host/proc/self/status', 'utf8').match(/^Uid:\s+(\d+)/m);
                assert.equal(Number(uid?.[1]), ${AndroidProcess.myUid()});
                assert.ok(fs.readFileSync('/opt/mybot/workspace/AGENTS.md', 'utf8').includes('Access the host file system through the `/host` mount only when the user explicitly asks you to.'));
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
            process?.let { if (it.isAlive) stopAgentProcess(it).assertSuccess() }
            device.unregister(owner).join()
            assertEquals(downloads, file.canonicalFile.parentFile)
            if (file.exists()) assertTrue(file.delete())
            val directory = File(storage.sessions, session)
            assertEquals(storage.sessions.canonicalFile, directory.canonicalFile.parentFile)
            if (directory.exists()) assertTrue(directory.deleteRecursively())
        }
    }
}
