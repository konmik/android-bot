package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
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
import androidx.lifecycle.ViewModelStore
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.DataPolicyCategory
import com.zoffl.android.bot.gateway.settings.DataPolicyDocument
import com.zoffl.android.bot.gateway.settings.DataPolicyEntry
import com.zoffl.android.bot.gateway.settings.DataPolicySection
import com.zoffl.android.bot.gateway.settings.DataPolicySource
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyScreen
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyUiState
import com.zoffl.android.bot.ui.settings.datapolicy.DataPolicyViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class DataPolicyScreenTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)
    private val store = ViewModelStore()

    private val sampleDocument = DataPolicyDocument(
        developer = "[Your Name or Company]",
        contact = "[your-privacy-email@example.com]",
        effectiveDate = "[YYYY-MM-DD]",
        shortVersion = listOf(
            "We run no developer servers.",
            "Data leaves only for configured services.",
        ),
        sections = listOf(
            DataPolicySection(
                id = "stays",
                category = DataPolicyCategory.Local,
                badge = "On device",
                title = "What stays on your phone",
                items = listOf(DataPolicyEntry("App storage data", "Chats stay in app storage.")),
            ),
            DataPolicySection(
                id = "leaves",
                category = DataPolicyCategory.External,
                badge = "Leaves phone",
                title = "What leaves your phone",
                items = listOf(DataPolicyEntry("AI providers", "Prompts go over HTTPS.")),
            ),
            DataPolicySection(
                id = "control",
                category = DataPolicyCategory.External,
                badge = "Local ADB",
                title = "Device control and permissions",
                items = listOf(DataPolicyEntry("Local Android debugging", "Uses local debugging.")),
            ),
            DataPolicySection(
                id = "security",
                category = DataPolicyCategory.Security,
                badge = "Security",
                title = "Security",
                items = listOf(DataPolicyEntry("Network transport", "Built-in providers use HTTPS.")),
            ),
            DataPolicySection(
                id = "deletion",
                category = DataPolicyCategory.Security,
                badge = "Deletion",
                title = "Retention and deletion",
                items = listOf(DataPolicyEntry("Zero developer storage", "We keep no data.")),
            ),
            DataPolicySection(
                id = "contact",
                category = DataPolicyCategory.Contact,
                badge = "Developer",
                title = "Changes and contact",
                items = listOf(DataPolicyEntry("Privacy contact", "Email [your-privacy-email@example.com].")),
            ),
        ),
    )

    @After
    fun close() {
        compose.runOnUiThread { store.clear() }
    }

    @Test
    fun displaysSummaryFiltersCardsDialogAndCopyActions() {
        val copied = mutableListOf<String>()
        val source = mockk<DataPolicySource> {
            coEvery { load() } returns Result.Success(sampleDocument)
        }
        val clipboard = mockk<AndroidClipboard> {
            coEvery { copy(any()) } coAnswers {
                copied.add(firstArg())
                Result.Success(Unit)
            }
        }
        val model = DataPolicyViewModel(source, clipboard)
        store.put("data-policy", model)

        compose.setContent { MaterialTheme { DataPolicyScreen(model) } }
        compose.waitUntil { model.state.value is DataPolicyUiState.Loaded }

        compose.onNodeWithText("We run no developer servers.").assertIsDisplayed()
        compose.onNodeWithText("What stays on your phone").assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Changes and contact"))
        compose.onNodeWithText("Changes and contact").assertIsDisplayed()

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Leaves phone") and hasClickAction())
        compose.onNode(hasText("Leaves phone") and hasClickAction()).performClick()
        compose.onNodeWithText("What leaves your phone").assertIsDisplayed()
        compose.onNodeWithText("Device control and permissions").assertIsDisplayed()
        compose.onNodeWithText("What stays on your phone").assertDoesNotExist()
        compose.onNodeWithText("Retention and deletion").assertDoesNotExist()

        compose.onNode(hasText("On device") and hasClickAction()).performClick()
        compose.onNodeWithText("What stays on your phone").assertIsDisplayed()
        compose.onNodeWithText("What leaves your phone").assertDoesNotExist()

        compose.onNode(hasText("Security & delete") and hasClickAction()).performClick()
        compose.onNode(hasText("Network transport", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Retention and deletion").assertIsDisplayed()
        compose.onNodeWithText("What stays on your phone").assertDoesNotExist()

        compose.onNode(hasText("Contact") and hasClickAction()).performClick()
        compose.onNodeWithText("Changes and contact").assertIsDisplayed()
        compose.onNodeWithText("Retention and deletion").assertDoesNotExist()

        compose.onNode(hasText("All") and hasClickAction()).performClick()
        compose.onNodeWithText("What stays on your phone").assertIsDisplayed()

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Copy policy"))
        compose.onNodeWithText("Copy policy").performClick()
        compose.onNodeWithText("Copied data policy text").assertIsDisplayed()
        compose.runOnIdle { assertTrue(copied.last().contains("Data policy for ${BuildConfig.APP_NAME}")) }

        compose.onNodeWithText("Full plain text").performClick()
        compose.onNode(hasText("Full plain-text policy") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("Copy") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(hasText("Copied data policy text") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("Close") and hasAnyAncestor(isDialog())).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun displaysErrorWhenCopyFails() {
        val source = mockk<DataPolicySource> {
            coEvery { load() } returns Result.Success(sampleDocument)
        }
        val clipboard = mockk<AndroidClipboard> {
            coEvery { copy(any()) } returns Result.Failure("Could not copy to the clipboard.")
        }
        val model = DataPolicyViewModel(source, clipboard)
        store.put("data-policy", model)

        compose.setContent { MaterialTheme { DataPolicyScreen(model) } }
        compose.waitUntil { model.state.value is DataPolicyUiState.Loaded }

        compose.onNode(hasScrollAction()).performScrollToNode(hasText("Copy policy"))
        compose.onNodeWithText("Copy policy").performClick()
        compose.onNodeWithText("Could not copy to the clipboard.").assertIsDisplayed()
    }

    @Test
    fun displaysErrorWhenPolicyLoadFails() {
        val source = mockk<DataPolicySource> {
            coEvery { load() } returns Result.Failure("Could not load the data policy.")
        }
        val clipboard = mockk<AndroidClipboard>()
        val model = DataPolicyViewModel(source, clipboard)
        store.put("data-policy", model)

        compose.setContent { MaterialTheme { DataPolicyScreen(model) } }
        compose.waitUntil { model.state.value is DataPolicyUiState.Failed }

        compose.onNodeWithText("Could not load the data policy.").assertIsDisplayed()
    }

    @Test
    fun navigatesFromSettingsHomeToDataPolicyAndBack() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = { Result.Success(BackupConnection()) },
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Data policy").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("What stays on your phone").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("What stays on your phone").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("App information").performScrollTo().assertIsDisplayed()
    }
}
