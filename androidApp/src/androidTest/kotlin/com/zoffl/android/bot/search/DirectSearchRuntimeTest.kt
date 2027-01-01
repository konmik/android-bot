package com.zoffl.android.bot.search

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.gateway.search.SearchEngineCatalogue
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.runtime.runGuestCommand
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.appJson
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.util.Comparator
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@LargeTest
class DirectSearchRuntimeTest {
    @Test
    fun packagedSearchReadsTheSelectedProviderAndKeyFromTheAppSocket() = runBlocking {
        val original = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val root = File(original.cacheDir, "sr-${UUID.randomUUID().toString().take(8)}").apply { check(mkdirs()) }
        val app = mockk<Application> {
            every { filesDir } returns root
            every { cacheDir } returns root
            every { noBackupFilesDir } returns root
            every { assets } returns original.assets
            every { applicationInfo } returns original.applicationInfo
        }
        val storage = AgentStorage(app, mockDispatchers(Dispatchers.IO))
        val device = testDeviceControl()
        try {
            storage.prepare().assertSuccess()
            File(storage.workspaceDirectory(), "fetch-fixture.mjs").writeText("""
                import assert from 'node:assert/strict';
                globalThis.fetch = async (input, options) => {
                  const url = new URL(input);
                  if (url.origin === 'https://api.keenable.ai') {
                    assert.equal(url.pathname, '/v1/search/public');
                    assert.equal(JSON.parse(options.body).query, 'search runtime');
                    assert.equal(new Headers(options.headers).has('X-API-Key'), false);
                    return Response.json({results: [
                      {title: 'Keenable result', url: 'https://example.com/', snippet: 'Fixture summary'},
                    ]});
                  }
                  assert.equal(url.origin, 'https://api.search.brave.com');
                  assert.equal(url.pathname, '/res/v1/web/search');
                  assert.equal(url.searchParams.get('q'), 'search runtime');
                  assert.equal(new Headers(options.headers).get('X-Subscription-Token'), 'fixture-key');
                  return Response.json({web: {results: [
                    {title: 'Example', url: 'https://example.com/', description: 'Fixture summary'},
                  ]}});
                };
            """.trimIndent())
            val catalogue = SearchEngineCatalogue(app, mockDispatchers(Dispatchers.IO))
            val providers = catalogue.load().assertSuccess()
            assertEquals(setOf("braveapi", "deepseek", "exaapi", "jina", "keenable", "linkup", "mojeek", "tavily"), providers.map { it.id }.toSet())
            assertTrue(providers.all { it.hasApiKey && it.requiresKey == (it.id != "keenable") })
            val settings = StoredWebSearch(SearchSettingsStore(app, mockDispatchers(Dispatchers.IO)), catalogue, mockDispatchers())
            settings.saveEngine("braveapi", "fixture-key", true).assertSuccess()

            val dispatchers = mockDispatchers(Dispatchers.IO)
            val socket = DeviceSocketGateway(storage, dispatchers)
            DeviceCommandHandler(settings, mockk(), mockk(), mockk(), device, mockk(), mockAppAnalytics(), socket, dispatchers)
            val socketRetention = socket.retain().assertSuccess()
            val launcher = LinuxProcesses(app, storage,
                AgentInstaller(app, storage, dispatchers), AndroidProcessGroups(dispatchers), dispatchers)
            val owner = device.register(DisplayPolicy.PhysicalAllowed)
            try {
                val command = "exec node --import /workspace/fetch-fixture.mjs /opt/com.zoffl.android.bot/.agents/skills/web-search/scripts/search.mjs 'search runtime'"
                val expected = """{"ok":true,"result":[{"title":"Example","url":"https://example.com/","summary":"Fixture summary"}]}"""
                val braveResult = runGuestCommand(launcher, "/workspace", owner, command, 180_000)
                assertEquals(appJson.parseToJsonElement(expected), appJson.parseToJsonElement(braveResult))
                settings.saveEngine("keenable", "", true).assertSuccess()
                val keenableResult = runGuestCommand(launcher, "/workspace", owner, command, 180_000)
                assertEquals(appJson.parseToJsonElement(expected.replace("Example", "Keenable result")), appJson.parseToJsonElement(keenableResult))
            } finally {
                socket.release(socketRetention)
                device.unregister(owner)
            }
        } finally {
            Files.walk(root.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }
}
