package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ComponentLayer
import com.zoffl.android.bot.gateway.settings.LicenseCatalog
import com.zoffl.android.bot.gateway.settings.LicenseCatalogue
import com.zoffl.android.bot.gateway.settings.LicenseFamily
import com.zoffl.android.bot.gateway.settings.LicensedComponent
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.ui.settings.licenses.LicensesScreen
import com.zoffl.android.bot.ui.settings.licenses.LicensesUiState
import com.zoffl.android.bot.ui.settings.licenses.LicensesViewModel
import com.zoffl.android.bot.ui.settings.licenses.formatLicenseTextForDisplay
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class LicensesScreenTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)
    private val store = ViewModelStore()

    private val sampleCatalog = LicenseCatalog(
        families = listOf(
            LicenseFamily("GPL-2.0", "GNU General Public License v2.0", true, "Canonical GPL v2 license text."),
            LicenseFamily("Apache-2.0", "Apache License 2.0", false, "Canonical Apache 2.0 license text."),
            LicenseFamily("MIT", "MIT License", false, "Canonical MIT license text."),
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

    @After
    fun close() {
        compose.runOnUiThread { store.clear() }
    }

    @Test
    fun displaysAccordionDialogsCopySearchAndLayerGrouping() {
        val copied = mutableListOf<String>()
        val catalogue = mockk<LicenseCatalogue> {
            coEvery { load() } returns Result.Success(sampleCatalog)
        }
        val clipboard = mockk<AndroidClipboard> {
            coEvery { copy(any()) } coAnswers {
                copied.add(firstArg())
                Result.Success(Unit)
            }
        }
        val model = LicensesViewModel(catalogue, clipboard)
        store.put("licenses", model)

        compose.setContent { MaterialTheme { LicensesScreen(model) } }
        compose.waitUntil { model.state.value is LicensesUiState.Loaded }

        compose.onNodeWithText("By license").assertDoesNotExist()
        compose.onNodeWithText("By layer").assertDoesNotExist()
        compose.onNodeWithText("Android app").assertIsDisplayed()
        compose.onNodeWithText("Koin").assertIsDisplayed()

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Linux environment"))
        compose.onNodeWithText("Linux environment").assertIsDisplayed().performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("PRoot"))
        compose.onNodeWithText("PRoot").assertIsDisplayed().performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Bundled with proot-COPYING."))
        compose.onNodeWithText("Copyright Termux PRoot contributors").assertIsDisplayed()
        compose.onNodeWithText("Source: https://github.com/termux/proot").assertIsDisplayed()
        compose.onNodeWithText("Bundled with proot-COPYING.").assertIsDisplayed()

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Copy"))
        compose.onNodeWithText("Copy").performClick()
        compose.onNodeWithText("Copied PRoot license").assertIsDisplayed()
        compose.runOnIdle { assertTrue(copied.last().contains("PRoot 5.1.107.105")) }

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Full GPL-2.0 text"))
        compose.onNodeWithText("Full GPL-2.0 text").performClick()
        compose.onNode(hasText("Canonical GPL v2 license text.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("Close") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()

        compose.onNode(hasScrollAction()).performScrollToNode(hasContentDescription("Filter by component or license"))
        compose.onNodeWithContentDescription("Filter by component or license").performTextReplacement("Node")
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Node.js"))
        compose.onNodeWithText("Node.js").assertIsDisplayed()
        compose.onNodeWithText("Koin").assertDoesNotExist()

        compose.onNodeWithContentDescription("Filter by component or license").performTextReplacement("no-such-library")
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("No matching components"))
        compose.onNodeWithText("No matching components").assertIsDisplayed()

        compose.onNodeWithContentDescription("Clear").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Clear").assertDoesNotExist()
        compose.onNodeWithText("Koin").assertIsDisplayed()
    }

    @Test
    fun displaysErrorWhenCatalogLoadFails() {
        val catalogue = mockk<LicenseCatalogue> {
            coEvery { load() } returns Result.Failure("Could not load open-source licenses.")
        }
        val clipboard = mockk<AndroidClipboard>()
        val model = LicensesViewModel(catalogue, clipboard)
        store.put("licenses", model)

        compose.setContent { MaterialTheme { LicensesScreen(model) } }
        compose.waitUntil { model.state.value is LicensesUiState.Failed }

        compose.onNodeWithText("Could not load open-source licenses.").assertIsDisplayed()
    }

    @Test
    fun navigatesFromSettingsHomeToOpenSourceLicensesAndBack() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Open-source licenses").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Android app").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Android app").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Koin"))
        compose.onNodeWithText("Koin").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("App information").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun formatLicenseTextReflowsWrappedLinesAndPreservesParagraphs() {
        val raw = "                                 Apache License\r\n" +
            "                           Version 2.0, January 2004\r\n\r\n" +
            "      \"License\" shall mean the terms and conditions\r\n" +
            "      for use, reproduction, and distribution."
        val formatted = formatLicenseTextForDisplay(raw)
        assertTrue(formatted == "Apache License Version 2.0, January 2004\n\n\"License\" shall mean the terms and conditions for use, reproduction, and distribution.")
    }
}
