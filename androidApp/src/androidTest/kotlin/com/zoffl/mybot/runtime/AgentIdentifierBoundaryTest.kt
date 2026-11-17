package com.zoffl.mybot.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.zoffl.mybot.ExactAlarmAccessRule
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.projects.ProjectCommands
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectManager
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.testDeviceSocketServer
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.core.context.GlobalContext

@LargeTest
class AgentIdentifierBoundaryTest {
    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    @Test
    fun packagedClientUsesPublicReferencesAndNotificationOpensItsOriginatingBot() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dependencies = GlobalContext.get()
        val commands = dependencies.get<ProjectCommands>()
        val projects = dependencies.get<ProjectManager>()
        val repository = dependencies.get<StoredProjectRepository>()
        val storage = dependencies.get<AgentStorage>()
        val device = dependencies.get<AndroidDeviceControl>()
        val schedules = dependencies.get<ScheduleTasks>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val folder = "identifier-test-${UUID.randomUUID()}"
        val cwd = "/projects/$folder/child"
        val session = UUID.randomUUID().toString()
        val title = "Identifier boundary $folder"
        val selected = projects.state.value.selectedFolder
        val initialActivities = mutableSetOf<MainActivity>()
        instrumentation.runOnMainSync {
            Stage.values().flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                .filterIsInstance<MainActivity>().forEach(initialActivities::add)
        }
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        testDeviceSocketServer().directory().assertSuccess()
        commands.command(buildJsonObject {
            put("operation", "create"); put("name", title); put("folder", folder)
        }).assertSuccess()
        val project = projects.state.value.projects.single { it.folder == folder }
        var owner: String? = null
        var process: Process? = null
        try {
            assertTrue(File(storage.projects, "$folder/child").mkdirs())
            owner = device.register(DisplayPolicy.VirtualOnly, cwd)
            val script = """
                import assert from 'node:assert/strict';
                import { request } from '/opt/mybot/.agents/skills/device-control/scripts/phone.mjs';
                const folder = '$folder';
                const cwd = '$cwd';
                const forbidden = new Set(['requestId', 'sessionId', 'conversationId', 'generation', 'targetGeneration', 'connectionGeneration', 'owner', 'inputOwner', 'inputLease', 'inputDeadline']);
                function publicValue(value) {
                  if (!value || typeof value !== 'object') return;
                  for (const [key, item] of Object.entries(value)) {
                    assert.ok(!forbidden.has(key), 'Private field exposed: ' + key);
                    publicValue(item);
                  }
                }
                async function call(command, args) {
                  const response = await request({ command, args, timeoutMs: 10000 });
                  assert.ok(!Object.hasOwn(response, 'id'), 'Transport request ID exposed');
                  assert.equal(response.ok, true, JSON.stringify(response));
                  publicValue(response);
                  return response.result;
                }
                const listed = await call('projects', { operation: 'list' });
                const project = listed.projects.find(project => project.folder === folder);
                assert.equal(project.id, folder);
                assert.deepEqual(Object.keys(project).sort(), ['cwd', 'folder', 'id', 'name']);
                let task;
                try {
                  task = (await call('schedule', {
                    operation: 'add', cwd, at: new Date(Date.now() + 86400000).toISOString(),
                    action: { type: 'pi', prompt: 'Identifier boundary fixture' }
                  })).task;
                  assert.match(task.id, /^[A-Za-z0-9_-]{22}$/);
                  const tasks = (await call('schedule', { operation: 'list' })).tasks;
                  assert.deepEqual(tasks.find(item => item.id === task.id), task);
                  const cancelled = await call('schedule', { operation: 'cancel', id: task.id });
                  assert.equal(cancelled.id, task.id);
                  assert.equal((await call('schedule', { operation: 'list' })).tasks.find(item => item.id === task.id).status, 'cancelled');
                } finally {
                  if (task) await call('schedule', { operation: 'delete', id: task.id });
                }
                assert.ok(!(await call('schedule', { operation: 'list' })).tasks.some(item => item.id === task.id));
                const extraFolder = folder + '-extra';
                const created = await call('projects', { operation: 'create', name: 'Identifier child', folder: extraFolder });
                try { assert.equal(created.project.id, extraFolder); }
                finally { await call('projects', { operation: 'delete', id: extraFolder }); }
                assert.ok(!(await call('projects', { operation: 'list' })).projects.some(item => item.folder === extraFolder));
                assert.equal((await call('notification', { title: '$title', body: 'Open the originating bot' })).posted, true);
                console.log('identifier-boundary-passed');
            """.trimIndent()
            val running = dependencies.get<AgentProcessLauncher>().launch(null, session, owner, cwd,
                listOf("/usr/local/bin/node", "--input-type=module", "--eval", script)).assertSuccess()
            process = running
            coroutineScope {
                val output = async(Dispatchers.IO) { running.inputStream.bufferedReader().use { it.readText() } }
                val errors = async(Dispatchers.IO) { running.errorStream.bufferedReader().use { it.readText() } }
                val exited = withContext(Dispatchers.IO) { running.waitFor(120, TimeUnit.SECONDS) }
                if (!exited) stopAgentProcess(running).assertSuccess()
                val stdout = output.await()
                val stderr = errors.await()
                assertTrue("Packaged client timed out: $stderr", exited)
                assertEquals("$stdout\n$stderr", 0, running.exitValue())
                assertTrue(stdout, "identifier-boundary-passed" in stdout)
            }
            val notification = manager.activeNotifications.single {
                it.notification.extras.getString(Notification.EXTRA_TITLE) == title
            }.notification
            val delivered = AtomicReference<Intent>()
            val finished = CountDownLatch(1)
            notification.contentIntent.send(context, 0, null, { _, intent, _, _, _ ->
                delivered.set(intent)
                finished.countDown()
            }, null)
            assertTrue("Notification launch did not finish", finished.await(5, TimeUnit.SECONDS))
            assertEquals(MainActivity::class.java.name, delivered.get().component?.className)
            assertEquals(project.folder, UserNotifications.notificationProjectFolder(delivered.get()))
        } finally {
            process?.let { if (it.isAlive) stopAgentProcess(it).assertSuccess() }
            owner?.let { device.unregister(it).join() }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                Stage.values().flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                    .filterIsInstance<MainActivity>().filterNot { it in initialActivities }.distinct().forEach { it.finish() }
            }
            manager.activeNotifications.filter { it.notification.extras.getString(Notification.EXTRA_TITLE) == title }
                .forEach { manager.cancel(it.tag, it.id) }
            repository.select(selected).assertSuccess()
            schedules.deleteForDirectory("/projects/$folder").assertSuccess()
            for (created in projects.state.value.projects.filter { it.folder == folder || it.folder == "$folder-extra" }) {
                projects.delete(created.folder).assertSuccess()
            }
            File(storage.sessions, session).let { if (it.exists()) assertTrue(it.deleteRecursively()) }
        }
    }
}
