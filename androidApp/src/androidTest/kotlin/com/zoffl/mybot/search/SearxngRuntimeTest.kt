package com.zoffl.mybot.search

import android.app.Application
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.content.res.AssetManager
import android.content.res.Resources
import android.content.res.loader.AssetsProvider
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.ParcelFileDescriptor
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.gateway.runtime.AgentProcessLauncher
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.gateway.settings.ProviderSettings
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
import com.zoffl.mybot.gateway.search.SearchProcessLauncher
import com.zoffl.mybot.gateway.search.executeSearch
import com.zoffl.mybot.stateful.search.SearchEngine

@LargeTest
class SearxngRuntimeTest {
    @Test
    fun bundledCatalogueLoadsWithoutCredentialsAndRemovesTemporarySearchFiles() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val original = instrumentation.targetContext.applicationContext
        val namespace = "search-runtime-${UUID.randomUUID()}"
        val root = File(original.cacheDir, namespace).apply { check(mkdirs()) }
        val cache = File(root, "cache").apply { check(mkdirs()) }
        val model = File(root, "model.json").apply { writeText("{\"apiKey\":null}") }
        val modelRequests = AtomicInteger()
        val isolatedResources = Resources(original.assets, original.resources.displayMetrics, original.resources.configuration)
        val provider = ResourcesProvider.empty(object : AssetsProvider {
            override fun loadAssetFd(path: String, accessMode: Int): AssetFileDescriptor? {
                if (path != "assets/runtime/model.json") return null
                modelRequests.incrementAndGet()
                return AssetFileDescriptor(ParcelFileDescriptor.open(model, ParcelFileDescriptor.MODE_READ_ONLY), 0, model.length())
            }
        })
        val loader = ResourcesLoader()
        val app = object : Application() {
            init { attachBaseContext(original) }
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = root
            override fun getCacheDir() = cache
            override fun getNoBackupFilesDir() = root
            override fun getAssets(): AssetManager = isolatedResources.assets
            override fun getResources(): Resources = isolatedResources
            override fun getSharedPreferences(name: String, mode: Int) = original.getSharedPreferences("$namespace-$name", mode)
        }
        val storage = AgentStorage(root)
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
            deviceControl.start(original).assertSuccess()
            val launcher = AgentProcessLauncher(app, storage, ProviderSettings(File(root, "credentials")),
                AgentInstaller(app, storage), deviceControl, Dispatchers.IO)

            val payload = withTimeout(180_000) {
                executeSearch(buildJsonObject { put("operation", "catalogue") }, storage.temporary, Dispatchers.IO, SearchProcessLauncher(launcher::openShell)).assertSuccess()
            }
            val engines = appJson.decodeFromJsonElement<List<SearchEngine>>(payload)

            assertTrue(engines.isNotEmpty())
            assertEquals(engines.size, engines.map { it.id }.distinct().size)
            assertTrue(engines.all { it.id.isNotBlank() && it.displayName.isNotBlank() })
            assertTrue(engines.all { !it.requiresKey || it.hasApiKey })
            assertTrue(engines.any { it.enabledByDefault && !it.requiresKey })
            assertTrue(File(storage.temporary, "search").listFiles().orEmpty().isEmpty())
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
