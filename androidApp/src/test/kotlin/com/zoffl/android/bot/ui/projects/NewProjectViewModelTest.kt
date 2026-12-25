package com.zoffl.android.bot.ui.projects

import com.zoffl.android.bot.R
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.ui.TestComponentState
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createNewProjectViewModel
import com.zoffl.android.bot.ui.readyProvider
import com.zoffl.android.bot.ui.readySearch
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NewProjectViewModelTest {
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun readyService() = TestComponents(
        TestComponentState(
            searchSettings = readySearch(),
            provider = readyProvider(),
            credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)),
            device = Readiness.Ready(DeviceControlState()),
        ),
    )

    @Test fun missingDefaultSearchSetsSetupRequired() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState.NeedsDefault(SearchSettings()))) }
        val model = createNewProjectViewModel(service, mockk<ProjectChats>())
        assertEquals(NewProjectUiState.SetupRequired, model.state.value)
    }

    @Test fun removingDefaultSearchUpdatesSetupRequired() = runTest {
        val service = readyService()
        val model = createNewProjectViewModel(service, mockk<ProjectChats>())
        assertEquals(NewProjectUiState.Ready, model.state.value)
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState.NeedsDefault(SearchSettings()))) }
        runCurrent()
        assertEquals(NewProjectUiState.SetupRequired, model.state.value)
    }

    @Test fun creationReturnsTheCreatedFolderIdAndAllowsRetryOnFailure() = runTest {
        var attempts = 0
        val model = createNewProjectViewModel(readyService(), mockk<ProjectChats> {
            coEvery { create(any(), any()) } coAnswers {
                if (++attempts == 1) Result.Failure("Folder exists") else Result.Success(Project("Created", "created"))
            }
        })
        assertEquals(UiText.Literal("Folder exists"), model.create("Project", "project").assertFailure())
        assertEquals("created", model.create("Project", "project").assertSuccess())
        assertEquals(2, attempts)
    }

    @Test fun readinessLossRejectsALateCreationResult() = runTest {
        val service = readyService()
        val pending = CompletableDeferred<String>()
        val model = createNewProjectViewModel(service, mockk<ProjectChats> {
            coEvery { create(any(), any()) } coAnswers { withContext(NonCancellable) { Result.Success(Project("Late", pending.await())) } }
        })
        val creation = async { model.create("Project", "project") }
        runCurrent()
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        assertEquals(NewProjectUiState.SetupRequired, model.state.value)
        pending.complete("late")
        assertNull(creation.await().assertFailure())
    }

    @Test fun unexpectedCreationFailuresReturnErrorsAndAllowRetry() = runTest {
        for (message in listOf("Storage unavailable", null)) {
            var attempts = 0
            val model = createNewProjectViewModel(readyService(), mockk<ProjectChats> {
                coEvery { create(any(), any()) } coAnswers {
                    if (++attempts == 1) throw IllegalStateException(message)
                    Result.Success(Project("Created", "created"))
                }
            })
            assertEquals(
                message?.let(UiText::Literal) ?: UiText.Resource(R.string.new_project_error_create),
                model.create("Project", "project").assertFailure(),
            )
            assertEquals("created", model.create("Project", "project").assertSuccess())
        }
    }

    @Test fun blankInputsDoNotStartCreation() = runTest {
        var requests = 0
        val model = createNewProjectViewModel(readyService(), mockk<ProjectChats> {
            coEvery { create(any(), any()) } coAnswers { requests++; Result.Success(Project("Created", "created")) }
        })
        model.create("", "").assertFailure()
        model.create("Project", "").assertFailure()
        model.create(" ", "folder").assertFailure()
        assertEquals(0, requests)
    }
}
