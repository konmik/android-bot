package com.zoffl.mybot.ui.projects

import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createNewProjectViewModel
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch
import com.zoffl.mybot.util.Result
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun missingDefaultSearchBlocksProjectCreation() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        var requests = 0
        val model = createNewProjectViewModel(service, mockk<ProjectChats> {
            coEvery { create(any(), any()) } coAnswers { requests++; Result.Success(Project("Created", "created")) }
        })
        model.create("Project", "project").assertFailure()
        assertEquals(0, requests)
        assertTrue(model.state.value.setupRequired)
    }

    @Test fun removingDefaultSearchUpdatesSetupRequiredAndBlocksCreation() = runTest {
        val service = readyService()
        var requests = 0
        val model = createNewProjectViewModel(service, mockk<ProjectChats> {
            coEvery { create(any(), any()) } coAnswers { requests++; Result.Success(Project("Created", "created")) }
        })
        assertFalse(model.state.value.setupRequired)
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        runCurrent()
        model.create("Project", "project").assertFailure()
        assertEquals(0, requests)
        assertTrue(model.state.value.setupRequired)
    }

    @Test fun creationReturnsTheCreatedFolderIdAndAllowsRetryOnFailure() = runTest {
        var attempts = 0
        val model = createNewProjectViewModel(readyService(), mockk<ProjectChats> {
            coEvery { create(any(), any()) } coAnswers {
                if (++attempts == 1) Result.Failure("Folder exists") else Result.Success(Project("Created", "created"))
            }
        })
        assertEquals("Folder exists", model.create("Project", "project").assertFailure())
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
        assertTrue(model.state.value.setupRequired)
        pending.complete("late")
        creation.await().assertFailure()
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
            assertEquals(message ?: "Could not create the project.", model.create("Project", "project").assertFailure())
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
