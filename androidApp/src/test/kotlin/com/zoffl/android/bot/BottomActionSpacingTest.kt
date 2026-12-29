package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.ui.main.MainScreen
import com.zoffl.android.bot.ui.main.MainUiState
import com.zoffl.android.bot.ui.main.MainViewModel
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupUiState
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionScreen
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionUiState
import com.zoffl.android.bot.ui.settings.backupconnection.BackupConnectionViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthScreen
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthUiState
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderDefaultRequirement
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorScreen
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorUiState
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderKeyPrompt
import com.zoffl.android.bot.ui.settings.providereditor.ProviderMethodOption
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionContent
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionRow
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionScreen
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionUiState
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialScreen
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialUiState
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueRow
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueScreen
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueUiState
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.android.bot.ui.settings.searchengine.DefaultEngineState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineScreen
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.android.bot.util.UiText
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class BottomActionSpacingTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)
    private lateinit var view: View

    @Test
    fun pairingActionsStayAboveNavigationControls() {
        val source = MutableStateFlow(AdbSetupUiState(AdbSetupConnection.NotConnected(waiting = false, timeoutDisabled = true)))
        val model = mockk<AdbSetupViewModel>(relaxed = true) { every { state } returns source }
        open { AdbSetupScreen({}, model) }
        assertNavigationSpacing("Start pairing")
    }

    @Test
    fun authenticationActionsStayAboveNavigationControlsAndKeyboard() {
        val source = MutableStateFlow(ProviderAuthUiState(providerName = "Test provider", stage = ProviderAuthStage.Active()))
        val model = mockk<ProviderAuthViewModel>(relaxed = true) { every { state } returns source }
        open { ProviderAuthScreen(ProviderRoute.Authentication("test", "oauth"), {}, {}, model) }
        assertNavigationSpacing("Continue", keyboard = true)
    }

    @Test
    fun providerEditorActionsConsumeNavigationAndKeyboardInsetsOnce() {
        val method = ProviderMethodOption("oauth", "OAuth", null, interactive = true, configured = false, selected = true)
        val source = MutableStateFlow<ProviderEditorUiState>(
            ProviderEditorUiState.Ready(
                draftId = "draft",
                providerName = "Test",
                configured = false,
                methods = listOf(method),
                selectedMethod = method,
                draftConnected = false,
                defaultRequirement = ProviderDefaultRequirement.Optional,
                useAsDefault = false,
                keyPrompt = ProviderKeyPrompt.Idle,
            ),
        )
        val model = mockk<ProviderEditorViewModel>(relaxed = true) { every { state } returns source }
        open { ProviderEditorScreen(ProviderRoute.Editor("test"), {}, {}, {}, model) }
        assertNavigationSpacing("Save", keyboard = true)
    }

    @Test
    fun searchEditorActionsConsumeNavigationAndKeyboardInsetsOnce() {
        val source = MutableStateFlow<SearchEngineUiState>(SearchEngineUiState.Loaded(
            SearchEngine("test", "Test", true, false), "", DefaultEngineState.FirstEngine, UiText.Literal("")))
        val model = mockk<SearchEngineViewModel>(relaxed = true) { every { state } returns source }
        open { SearchEngineScreen(SettingsDestination.SearchEditor("test", false), {}, {}, model) }
        assertNavigationSpacing("Save", keyboard = true)
    }

    @Test
    fun screenCredentialActionsKeepTheStandardGapAboveNavigationControls() {
        val source = MutableStateFlow<ScreenCredentialUiState>(
            ScreenCredentialUiState.Ready(
                defaultKind = CredentialKind.None,
                statusMessageRes = R.string.screen_credential_status_none,
                canRemove = false,
            ),
        )
        val model = mockk<ScreenCredentialViewModel>(relaxed = true) { every { state } returns source }
        open { ScreenCredentialScreen(model) }
        assertScrollableActionGap("Save")
    }

    @Test
    fun backupActionsKeepTheStandardGapAboveNavigationControls() {
        val source = MutableStateFlow<BackupConnectionUiState>(BackupConnectionUiState.Loaded(connection = BackupConnection()))
        val model = mockk<BackupConnectionViewModel>(relaxed = true) { every { state } returns source }
        open(520.dp) { BackupConnectionScreen({}, model) }
        assertScrollableActionGap("Save", expected = 16f)
    }

    @Test
    fun providerSelectionListDrawsBehindNavigationControls() {
        val rows = (1..20).map { ProviderSelectionRow("p$it", "Provider $it", null) }
        val source = MutableStateFlow(ProviderSelectionUiState(content = ProviderSelectionContent.Loaded(rows, null, null)))
        val model = mockk<ProviderSelectionViewModel>(relaxed = true) { every { state } returns source }
        open { ProviderSelectionScreen({}, {}, model) }
        assertScrollViewportReachesBottomAndClearsLastItem("Provider 20")
    }

    @Test
    fun mainScreenListDrawsBehindNavigationControlsWhileFabStaysAbove() {
        val projects = (1..20).map { Project("Project $it", "p$it") }
        val source = MutableStateFlow<MainUiState>(MainUiState.Ready(projects))
        val model = mockk<MainViewModel>(relaxed = true) { every { state } returns source }
        open { MainScreen({}, {}, {}, {}, {}, {}, {}, {}, {}, model) }
        val fab = compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        val initialFabBottom = fab.fetchSemanticsNode().boundsInRoot.bottom
        val navigation = with(compose.density) { 48.dp.roundToPx() }
        insets(navigation)
        assertEquals("FAB must stay above navigation controls", navigation.toFloat(),
            initialFabBottom - fab.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        assertScrollViewportReachesBottom()
    }

    @Test
    fun settingsScrollableListDrawsBehindNavigationControls() {
        val rows = (1..20).map { SearchCatalogueRow("s$it", "Engine $it", R.string.search_engine_optional) }
        val source = MutableStateFlow<SearchCatalogueUiState>(SearchCatalogueUiState.Loaded(rows))
        val model = mockk<SearchCatalogueViewModel>(relaxed = true) { every { state } returns source }
        open { SearchCatalogueScreen({}, model) }
        assertScrollViewportReachesBottomAndClearsLastItem("Engine 20")
    }

    @Test
    fun adbSetupConnectedListDrawsBehindNavigationControls() {
        val source = MutableStateFlow(AdbSetupUiState(AdbSetupConnection.Connected))
        val model = mockk<AdbSetupViewModel>(relaxed = true) { every { state } returns source }
        open { AdbSetupScreen({}, model) }
        val navigation = with(compose.density) { 48.dp.roundToPx() }
        insets(navigation)
        assertScrollViewportReachesBottom()
    }

    private fun open(height: Dp? = null, content: @Composable () -> Unit) {
        compose.setContent {
            view = LocalView.current
            MaterialTheme {
                Box((if (height == null) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(height)).testTag("viewport")) {
                    content()
                }
            }
        }
        insets(0)
    }

    private fun insets(navigation: Int, keyboard: Int = 0) {
        compose.runOnIdle {
            ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navigation))
                .setVisible(WindowInsetsCompat.Type.navigationBars(), navigation > 0)
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard))
                .setVisible(WindowInsetsCompat.Type.ime(), keyboard > 0)
                .build())
        }
        compose.waitForIdle()
    }

    private fun assertNavigationSpacing(label: String, keyboard: Boolean = false) {
        val button = compose.onNodeWithText(label).assertIsDisplayed()
        val initialBottom = button.fetchSemanticsNode().boundsInRoot.bottom
        val navigation = with(compose.density) { 48.dp.roundToPx() }
        insets(navigation)
        assertEquals("Navigation controls must reserve their height below $label", navigation.toFloat(),
            initialBottom - button.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        if (keyboard) {
            val ime = with(compose.density) { 200.dp.roundToPx() }
            insets(navigation, ime)
            assertEquals("The keyboard and navigation area must be consumed once below $label", ime.toFloat(),
                initialBottom - button.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        }
    }

    private fun assertScrollableActionGap(label: String, expected: Float = 12f) {
        val navigation = with(compose.density) { 48.dp.roundToPx() }
        insets(navigation)
        assertScrollViewportReachesBottom()
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100000f) }
        compose.waitForIdle()
        val button = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val root = compose.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
        val gap = with(compose.density) { (root.bottom - navigation - button.bottom).toDp().value }
        assertEquals("$label must keep its standard action gap above navigation controls", expected, gap, 0.5f)
    }

    private fun assertScrollViewportReachesBottom() {
        val root = compose.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
        val scroll = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
        assertEquals("Scrollable viewport must extend to the bottom edge behind navigation controls", root.bottom, scroll.bottom, 1f)
    }

    private fun assertScrollViewportReachesBottomAndClearsLastItem(lastLabel: String) {
        val navigation = with(compose.density) { 48.dp.roundToPx() }
        insets(navigation)
        assertScrollViewportReachesBottom()
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100000f) }
        compose.waitForIdle()
        val root = compose.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
        val lastItem = compose.onNodeWithText(lastLabel).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("$lastLabel must scroll above navigation controls", lastItem.bottom <= root.bottom - navigation + 1f)
    }
}
