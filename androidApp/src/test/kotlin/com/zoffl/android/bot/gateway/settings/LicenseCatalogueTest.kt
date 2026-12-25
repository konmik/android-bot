package com.zoffl.android.bot.gateway.settings

import android.app.Application
import android.content.Context
import android.content.res.AssetManager
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.util.Result
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LicenseCatalogueTest {
    @Test
    fun loadsBundledLicensesAssetWithAllFamiliesAndLayers() = runTest {
        val catalogue = LicenseCatalogue(RuntimeEnvironment.getApplication(), mockDispatchers())
        val result = catalogue.load()
        val catalog = assertIs<Result.Success<LicenseCatalog>>(result).value

        assertEquals(
            listOf("GPL-2.0", "GPL-3.0", "LGPL-2.1", "LGPL-3.0", "Apache-2.0", "MIT", "BSD-3-Clause", "ISC", "Other"),
            catalog.families.map { it.id },
        )
        assertTrue(catalog.families.all { it.text.isNotBlank() })
        assertTrue(catalog.components.isNotEmpty())
        val familyIds = catalog.families.map { it.id }.toSet()
        assertTrue(catalog.components.all { it.licenseId in familyIds })
        assertEquals(
            setOf(ComponentLayer.AndroidApp, ComponentLayer.AgentRuntime, ComponentLayer.LinuxEnvironment),
            catalog.components.map { it.layer }.toSet(),
        )
        assertTrue(catalog.components.any { it.name == "PRoot" && it.notice?.contains("proot-COPYING") == true })
        assertTrue(catalog.components.any { it.name == "libtalloc" && it.notice?.contains("talloc-notices.h") == true })
        assertTrue(catalog.components.any { it.name == "sun-security-android" && it.notice?.contains("Classpath Exception") == true })
    }

    @Test
    fun returnsFailureWhenAssetCannotBeRead() = runTest {
        val assets = mockk<AssetManager> {
            every { open("licenses.json") } throws IOException("missing asset")
        }
        val context = mockk<Context> {
            every { this@mockk.assets } returns assets
            every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
        }
        val catalogue = LicenseCatalogue(context, mockDispatchers())
        val failure = assertIs<Result.Failure<String>>(catalogue.load())
        assertEquals("Could not load open-source licenses.", failure.error)
    }
}
