package com.zoffl.android.bot.ui.settings

import android.content.res.Resources
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.ComponentLayer
import com.zoffl.android.bot.gateway.settings.LicenseCatalog
import com.zoffl.android.bot.gateway.settings.LicenseCatalogue
import com.zoffl.android.bot.gateway.settings.LicenseFamily
import com.zoffl.android.bot.gateway.settings.LicensedComponent
import com.zoffl.android.bot.ui.settings.licenses.LicensesUiState
import com.zoffl.android.bot.ui.settings.licenses.LicensesViewModel
import com.zoffl.android.bot.ui.settings.licenses.filterLicenseGroups
import com.zoffl.android.bot.ui.settings.licenses.formatComponentNotice
import com.zoffl.android.bot.ui.settings.licenses.layerDisplayName
import com.zoffl.android.bot.ui.settings.licenses.projectLicenseCatalog
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LicensesViewModelTest {
    private val sampleCatalog = LicenseCatalog(
        families = listOf(
            LicenseFamily("GPL-2.0", "GNU General Public License v2.0", true, "GPL v2 text"),
            LicenseFamily("LGPL-3.0", "GNU Lesser General Public License v3.0", true, "LGPL v3 text"),
            LicenseFamily("Apache-2.0", "Apache License 2.0", false, "Apache 2 text"),
            LicenseFamily("MIT", "MIT License", false, "MIT text"),
        ),
        components = listOf(
            LicensedComponent(
                id = "proot",
                name = "PRoot",
                version = "5.1.107.105",
                layer = ComponentLayer.LinuxEnvironment,
                licenseId = "GPL-2.0",
                spdx = "GPL-2.0",
                copyright = "Copyright Termux PRoot contributors",
                sourceUrl = "https://github.com/termux/proot",
                notice = "Bundled with proot-COPYING.",
            ),
            LicensedComponent(
                id = "libtalloc",
                name = "libtalloc",
                version = "2.6.0",
                layer = ComponentLayer.LinuxEnvironment,
                licenseId = "LGPL-3.0",
                spdx = "LGPL-3.0",
                copyright = "Copyright Samba Team",
                sourceUrl = "https://talloc.samba.org/",
                notice = "Includes talloc-notices.h.",
            ),
            LicensedComponent(
                id = "koin",
                name = "Koin",
                version = "4.2.2",
                layer = ComponentLayer.AndroidApp,
                licenseId = "Apache-2.0",
                spdx = "Apache-2.0",
                copyright = "Copyright Kotzilla",
                sourceUrl = "https://github.com/InsertKoinIO/koin",
            ),
            LicensedComponent(
                id = "nodejs",
                name = "Node.js",
                version = "26.15.1",
                layer = ComponentLayer.AgentRuntime,
                licenseId = "MIT",
                spdx = "MIT",
                copyright = "Copyright Node.js contributors",
                sourceUrl = "https://github.com/nodejs/node",
            ),
        ),
    )

    private fun testWithMain(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            action(store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun loadsCatalogFromLoadingToLoaded() = testWithMain { store ->
        val pending = CompletableDeferred<Result<LicenseCatalog, String>>()
        val catalogue = mockk<LicenseCatalogue> {
            coEvery { load() } coAnswers { pending.await() }
        }
        val clipboard = mockk<AndroidClipboard>()
        val model = LicensesViewModel(catalogue, clipboard)
        store.put("licenses", model)
        runCurrent()
        assertIs<LicensesUiState.Loading>(model.state.value)
        pending.complete(Result.Success(sampleCatalog))
        runCurrent()
        val loaded = assertIs<LicensesUiState.Loaded>(model.state.value)
        assertEquals(projectLicenseCatalog(sampleCatalog), loaded)
        coVerify(exactly = 1) { catalogue.load() }
    }

    @Test
    fun reportsFailureWhenCatalogCannotBeLoaded() = testWithMain { store ->
        val catalogue = mockk<LicenseCatalogue> {
            coEvery { load() } returns Result.Failure("Could not load open-source licenses.")
        }
        val clipboard = mockk<AndroidClipboard>()
        val model = LicensesViewModel(catalogue, clipboard)
        store.put("licenses", model)
        runCurrent()
        val failed = assertIs<LicensesUiState.Failed>(model.state.value)
        assertEquals("Could not load open-source licenses.", failed.message)
    }

    @Test
    fun copyTextDelegatesToClipboardGateway() = testWithMain { store ->
        val catalogue = mockk<LicenseCatalogue> {
            coEvery { load() } returns Result.Success(sampleCatalog)
        }
        val clipboard = mockk<AndroidClipboard> {
            coEvery { copy("license notice") } returns Result.Success(Unit)
        }
        val model = LicensesViewModel(catalogue, clipboard)
        store.put("licenses", model)
        runCurrent()
        val result = model.copyText("license notice")
        assertEquals(Result.Success(Unit), result)
        coVerify(exactly = 1) { clipboard.copy("license notice") }
    }

    private val resources = mockk<Resources> {
        every { getString(R.string.licenses_layer_android_app) } returns "Android app"
        every { getString(R.string.licenses_layer_agent_runtime) } returns "Agent runtime"
        every { getString(R.string.licenses_layer_linux_environment) } returns "Linux environment"
        every { getString(R.string.licenses_copy_license_line, any()) } answers { "License: ${secondArg<Array<Any>>().first()}" }
        every { getString(R.string.licenses_copy_layer_line, any()) } answers { "Layer: ${secondArg<Array<Any>>().first()}" }
        every { getString(R.string.licenses_source_line, any()) } answers { "Source: ${secondArg<Array<Any>>().first()}" }
    }

    @Test
    fun groupsByLayerInLayerOrder() {
        val projected = projectLicenseCatalog(sampleCatalog)
        val groups = filterLicenseGroups(projected.groups, "", resources)
        assertEquals(listOf("Android app", "Agent runtime", "Linux environment"), groups.map { it.title })
        assertEquals(listOf("Koin"), groups[0].items.map { it.name })
        assertEquals(listOf("Node.js"), groups[1].items.map { it.name })
        assertEquals(listOf("PRoot", "libtalloc"), groups[2].items.map { it.name })
    }

    @Test
    fun filtersByNameSpdxLayerCopyrightAndHandlesNoMatches() {
        val projected = projectLicenseCatalog(sampleCatalog)
        assertEquals(
            listOf("Koin"),
            filterLicenseGroups(projected.groups, "koin", resources).flatMap { it.items }.map { it.name },
        )
        assertEquals(
            listOf("libtalloc"),
            filterLicenseGroups(projected.groups, "LGPL-3.0", resources).flatMap { it.items }.map { it.name },
        )
        assertEquals(
            listOf("Node.js"),
            filterLicenseGroups(projected.groups, "agent runtime", resources).flatMap { it.items }.map { it.name },
        )
        assertEquals(
            listOf("Koin"),
            filterLicenseGroups(projected.groups, "Kotzilla", resources).flatMap { it.items }.map { it.name },
        )
        assertTrue(filterLicenseGroups(projected.groups, "nonexistent-package", resources).isEmpty())
    }

    @Test
    fun formatsComponentNoticeWithOptionalNoticeAndFamilyText() {
        val projected = projectLicenseCatalog(sampleCatalog)
        val proot = projected.groups.flatMap { it.items }.first { it.id == "proot" }
        val formatted = formatComponentNotice(proot, resources)
        assertTrue(formatted.contains("PRoot 5.1.107.105"))
        assertTrue(formatted.contains("License: GPL-2.0"))
        assertTrue(formatted.contains("Layer: Linux environment"))
        assertTrue(formatted.contains("Copyright Termux PRoot contributors"))
        assertTrue(formatted.contains("Source: https://github.com/termux/proot"))
        assertTrue(formatted.contains("Bundled with proot-COPYING."))
        assertTrue(formatted.contains("GPL v2 text"))

        val koin = projected.groups.flatMap { it.items }.first { it.id == "koin" }
        assertNull(koin.notice)
        val formattedWithoutFamily = formatComponentNotice(koin.copy(family = null), resources)
        assertTrue(formattedWithoutFamily.contains("Koin 4.2.2"))
        assertEquals("Android app", layerDisplayName(ComponentLayer.AndroidApp, resources))
        assertEquals("Agent runtime", layerDisplayName(ComponentLayer.AgentRuntime, resources))
        assertEquals("Linux environment", layerDisplayName(ComponentLayer.LinuxEnvironment, resources))
    }
}
