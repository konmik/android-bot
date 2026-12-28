package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.CredentialAttention

import com.zoffl.android.bot.util.Result

import androidx.test.espresso.Espresso.closeSoftKeyboard

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.openChatFromNotification
import com.zoffl.android.bot.ui.rememberAppBackStack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ScreenCredentialSetupTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val project = Project("First project", "first")

    @Test
    fun missingCredentialHidesEveryChatEntryAndOpensEditor() {
        var selections = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), providers = fixtureProvider(authenticatedModelCatalog()), projects = ProjectsState(listOf(project)))),
                onSend = {},
                onSelectProject = onSelectProject@{
                    selections++
                    Result.Success(Unit)
                },
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNode(hasText("Set up screen unlock") and hasClickAction().not()).assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithText("First project").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.onNode(hasText("Set up screen unlock") and hasClickAction()).performClick()
        compose.onNodeWithText("PIN").assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        compose.onNodeWithText("Password")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        compose.onNodeWithText("No PIN or password")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        compose.onNodeWithText("Letters, numbers, and symbols").performClick()
        compose.onNodeWithText("Password").assertIsSelected()
        compose.onNodeWithText("Screen password").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Wake the screen without a credential").performScrollTo().performClick()
        compose.onNodeWithText("No PIN or password").assertIsSelected()
        compose.onNodeWithTag("screen-credential-input").assertDoesNotExist()
        compose.onNodeWithText("Numbers only").performScrollTo().performClick()
        compose.onNodeWithText("PIN").assertIsSelected()
        compose.onNodeWithText("Screen PIN").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("screen-credential-input").assert(SemanticsMatcher.expectValue(SemanticsProperties.Password, Unit))
        compose.runOnIdle { assertEquals(0, selections) }
    }

    @Test
    fun savingAndRemovingCredentialUpdatesNavigationWithoutRestart() {
        var status by mutableStateOf<CredentialStatus>(Readiness.NotSetUp)
        var saves = 0
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = status, providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                saveScreenCredential = saveScreenCredential@{ kind, _ ->
                    saves++
                    status = Readiness.Ready(ScreenCredentialState(kind))
                    Result.Success(Unit)
                },
                removeScreenCredential = removeScreenCredential@{
                    status = Readiness.NotSetUp
                    Result.Success(Unit)
                },
            )
        }
        compose.onNode(hasText("Set up screen unlock") and hasClickAction()).performClick()
        compose.onNodeWithTag("screen-credential-input").performTextInput("528194")
        closeSoftKeyboard()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("The Save tap must submit the credential once.", 1, saves) }
        compose.onNodeWithText("Screen credential saved.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Screen unlock").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNode(hasText("Set up screen unlock") and hasClickAction().not()).assertIsDisplayed()
    }

    @Test
    fun noCredentialChoiceClearsDraftCompletesSetupAndCanBeReplaced() {
        var status by mutableStateOf<CredentialStatus>(Readiness.NotSetUp)
        val savedKinds = mutableListOf<CredentialKind>()
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = status, providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                saveScreenCredential = saveScreenCredential@{ kind, secret ->
                    savedKinds.add(kind)
                    if (kind == CredentialKind.None) assertTrue(secret.isEmpty())
                    status = Readiness.Ready(ScreenCredentialState(kind))
                    Result.Success(Unit)
                },
                removeScreenCredential = removeScreenCredential@{
                    status = Readiness.NotSetUp
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithText("Scheduled tasks may need to unlock your phone to use apps. Most of the time this runs on a virtual screen, so your main screen stays off and uninterrupted.").assertIsDisplayed()
        compose.onNode(hasText("Set up screen unlock") and hasClickAction()).performClick()
        compose.onNodeWithTag("screen-credential-input").performTextInput("528194")
        compose.onNodeWithText("No PIN or password").performScrollTo().performClick()
        compose.onNodeWithTag("screen-credential-input").assertDoesNotExist()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.onNodeWithText("No PIN or password needed.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Screen unlock").performScrollTo().performClick()
        compose.onNodeWithText("No PIN or password").assertIsSelected()
        compose.onNodeWithTag("screen-credential-input").assertDoesNotExist()
        compose.onNodeWithText("Password", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithTag("screen-credential-input").performTextInput("Private % 42")
        closeSoftKeyboard()
        compose.onNodeWithText("Save").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(CredentialKind.None, CredentialKind.Password), savedKinds) }
        compose.onNodeWithText("Password saved.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Remove").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNode(hasText("Set up screen unlock") and hasClickAction().not()).assertIsDisplayed()
    }

    @Test
    fun stoppedAndRestoredEditorDoesNotRetainDraftAndProtectsWindow() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.NotStarted(), providers = fixtureProvider(authenticatedModelCatalog()))),
                onSend = {},
                loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
            )
        }
        compose.onNode(hasText("Set up screen unlock") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithTag("screen-credential-input").performTextInput("528194")
        compose.runOnIdle {
            assertTrue(compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithTag("screen-credential-input").performTextInput("528194")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(0, compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Test
    fun notificationRequiresReadySetupAndRejectedRequestsAreNotReplayed() {
        var status by mutableStateOf<CredentialStatus>(Readiness.NotSetUp)
        var connected by mutableStateOf(false)
        lateinit var backStack: NavBackStack<NavKey>
        var selections = 0
        compose.setContent {
            backStack = rememberAppBackStack(Destination.Chat(project.folder))
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(connected), credentialStatus = status, providers = fixtureProvider(authenticatedModelCatalog()), projects = ProjectsState(listOf(project)))),
                onSend = {},
                backStack = backStack,
                onSelectProject = onSelectProject@{
                    selections++
                    Result.Success(Unit)
                },
            )
        }
        compose.runOnIdle { assertEquals(0, selections); status = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)) }
        compose.runOnIdle { assertEquals(0, selections); connected = true }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, selections)
            backStack.openChatFromNotification(Destination.Chat(project.folder))
        }
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, selections); status = Readiness.Partial(CredentialAttention()) }
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.runOnIdle { status = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)) }
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, selections) }
    }

    @Test
    fun suspendedProjectSelectionCannotReopenAfterReadinessLoss() {
        var status by mutableStateOf<CredentialStatus>(storedScreenCredential())
        val selected = CompletableDeferred<Unit>()
        var started = false
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(true), credentialStatus = status, providers = fixtureProvider(authenticatedModelCatalog()), projects = ProjectsState(listOf(project)))),
                onSend = {},
                onSelectProject = onSelectProject@{
                    started = true; withContext(NonCancellable) { selected.await() }
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithText(project.name).performClick()
        compose.waitUntil { started }
        compose.runOnIdle { status = Readiness.NotSetUp }
        compose.waitForIdle()
        compose.runOnIdle { selected.complete(Unit) }
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNode(hasText("Set up screen unlock") and hasClickAction().not()).assertIsDisplayed()
    }

    @Test
    fun newProjectSubmissionCannotCompleteIntoChatAfterAdbLoss() {
        var connected by mutableStateOf(true)
        val created = CompletableDeferred<String>()
        var started = false
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(connected), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog()), projects = ProjectsState(listOf(project)))),
                onSend = {},
                onCreateProject = onCreateProject@{ _, _ ->
                    started = true
                    Result.Success(withContext(NonCancellable) { created.await() })
                },
            )
        }
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNodeWithText("Project name").performTextInput("New bot")
        compose.onNodeWithText("Folder name").performTextInput("new-bot")
        compose.onNodeWithText("Create").performClick()
        compose.waitUntil { started }
        compose.runOnIdle { connected = false }
        compose.waitForIdle()
        compose.runOnIdle { created.complete(project.folder) }
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithText("Create").assertDoesNotExist()
    }

    @Test
    fun restoredChatAndSendAreBlockedAfterCredentialRemoval() {
        val service = TestComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(),
            device = fixtureDevice(true), credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog())))
        var selected = 0
        var sent = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            DisposableEffect(Unit) {
                onDispose { service.update { it.copy(credentialStatus = Readiness.NotSetUp) } }
            }
            App(
                components = service,
                onSend = { sent++ },
                onSelectProject = onSelectProject@{
                    selected++
                    Result.Success(Unit)
                },
            )
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Do not send")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNode(hasText("Set up screen unlock") and hasClickAction().not()).assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, selected); assertEquals(0, sent) }
    }
}
