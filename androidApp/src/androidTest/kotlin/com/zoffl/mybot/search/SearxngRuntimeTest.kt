package com.zoffl.mybot.search

import com.zoffl.mybot.gateway.search.SearchProcess


import android.content.Context

import io.mockk.mockk
import io.mockk.every
import io.mockk.spyk
import android.app.Application
import android.content.res.AssetFileDescriptor
import android.content.res.Resources
import android.content.res.loader.AssetsProvider
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.ParcelFileDescriptor
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AndroidProcessGroups
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.search.SearchEngineNames
import com.zoffl.mybot.runtime.runGuestCommand
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.testAdbSetup
import com.zoffl.mybot.testDeviceControl
import java.io.File
import java.nio.file.Files
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.stateful.search.SearchEngine

@LargeTest
class SearxngRuntimeTest {
    @Test
    fun bundledCatalogueAndAgentSearchRunWithoutCredentialsAndRemoveTemporaryFiles() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = instrumentation.targetContext.applicationContext
        val namespace = "sr-${UUID.randomUUID().toString().take(8)}"
        val root = File(original.cacheDir, namespace).apply { check(mkdirs()) }
        val cache = File(root, "cache").apply { check(mkdirs()) }
        val model = File(root, "model.json").apply { writeText("{\"apiKey\":null}") }
        val modelRequests = AtomicInteger()
        val isolatedResources = Resources(original.assets, original.resources.displayMetrics, original.resources.configuration)
        val assetsProvider = mockk<AssetsProvider> {
            every { loadAssetFd(any(), any()) } answers {
                if (firstArg<String>() != "assets/runtime/model.json") null else {
                    modelRequests.incrementAndGet()
                    AssetFileDescriptor(ParcelFileDescriptor.open(model, ParcelFileDescriptor.MODE_READ_ONLY), 0, model.length())
                }
            }
        }
        val provider = ResourcesProvider.empty(assetsProvider)
        val loader = ResourcesLoader()
        val app = spyk(original.applicationContext as Application).apply {
            every { applicationContext } returns this
            every { filesDir } answers { root }
            every { cacheDir } answers { cache }
            every { noBackupFilesDir } answers { root }
            every { assets } answers { isolatedResources.assets }
            every { resources } answers { isolatedResources }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); original.getSharedPreferences("$namespace-$name", mode) }
        }
        val storage = AgentStorage(mockk<Context> { every { filesDir } returns root })
        val deviceControl = testDeviceControl()
        try {
            instrumentation.runOnMainSync {
                loader.addProvider(provider)
                isolatedResources.addLoaders(loader)
            }
            app.assets.open("runtime/model.json").use { input ->
                check(modelRequests.get() > 0) { "The test model asset override was not used." }
                assertEquals("{\"apiKey\":null}", input.bufferedReader().readText())
            }
            val socket = DeviceSocketServer(Dispatchers.IO)
            val launcher = LinuxProcesses(app, storage,
                AgentInstaller(app, storage), deviceControl, socket, AndroidProcessGroups(Dispatchers.IO), Dispatchers.IO)
            val process = SearchProcess(storage, Dispatchers.IO, launcher)

            val payload = withTimeout(180_000) {
                process.execute(buildJsonObject { put("operation", "catalogue") }).assertSuccess()
            }
            val engines = appJson.decodeFromJsonElement<List<SearchEngine>>(payload)

            assertTrue(engines.isNotEmpty())
            assertEquals(engines.size, engines.map { it.id }.distinct().size)
            assertTrue(engines.all { it.id.isNotBlank() && it.displayName.isNotBlank() })
            assertTrue(engines.all { !it.requiresKey || it.hasApiKey })
            assertTrue(engines.any { it.enabledByDefault && !it.requiresKey })
            assertTrue(File(storage.temporary, "search").listFiles().orEmpty().isEmpty())

            File(root, "search.json").writeText("""{"engines":["currency"],"defaultEngine":"currency"}""")
            val search = StoredWebSearch(app, Dispatchers.IO, SearchEngineNames(app), process)
            socket.start(app, DeviceCommandRouter(search, mockk(), mockk(), mockk(), deviceControl, mockk())).assertSuccess()
            val owner = deviceControl.register(DisplayPolicy.PhysicalAllowed)
            try {
                val command = "exec node /opt/mybot/.agents/skills/web-search/scripts/search.mjs 'search runtime'"
                val stdout = runGuestCommand(launcher, "/workspace", owner, command, 60_000)
                assertEquals(appJson.parseToJsonElement("""{"ok":true,"result":[]}"""), appJson.parseToJsonElement(stdout))
                assertTrue(storage.temporary.listFiles().orEmpty().none { it.name.startsWith("mybot-search-") })
            } finally {
                deviceControl.unregister(owner).join()
            }
        } finally {
            testAdbSetup().start(original)
            instrumentation.runOnMainSync {
                isolatedResources.removeLoaders(loader)
                loader.clearProviders()
            }
            provider.close()
            original.deleteSharedPreferences("$namespace-adb")
            Files.walk(root.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }
}
