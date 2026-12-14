package com.zoffl.mybot.ui.projects

import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createNewProjectViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.util.Result
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.settings.CredentialKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class NewProjectViewModelTest {
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun readyService() = TestComponents(TestComponentState(searchSettings = readySearch(), provider = readyProvider(),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), device = Readiness.Ready(DeviceControlState())))

    private fun draft(service: TestComponents, projects: ProjectChats) =
        createNewProjectViewModel(SavedStateHandle(), service, projects).also {
            it.editProjectName("Project")
            it.editProjectFolder("project")
        }

    @Test fun missingDefaultSearchBlocksProjectCreation() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        var requests = 0
        val model = draft(service, mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { requests++; Result.Success(Project("Created", "created")) } })
        model.create()
        assertEquals(0, requests)
        assertTrue(model.state.value.setupRequired)
        assertNull(model.state.value.createdProjectFolder)
    }

    @Test fun removingDefaultSearchBlocksAnExistingProjectDraft() = runTest {
        val service = readyService()
        var requests = 0
        val model = draft(service, mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { requests++; Result.Success(Project("Created", "created")) } })
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        runCurrent()
        model.create()
        assertEquals(0, requests)
        assertTrue(model.state.value.setupRequired)
        assertNull(model.state.value.createdProjectFolder)
    }

    @Test fun creationOwnsItsProgressAndPublishesOnlyTheCreatedId() = runTest {
        val service = readyService()
        val pending = CompletableDeferred<String>()
        val requests = mutableListOf<Pair<String, String>>()
        val model = draft(service, mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { val name: String = arg(0); val folder: String = arg(1); requests.add(name to folder); Result.Success(Project(name, pending.await())) } })
        val originalApp = service.snapshot()
        model.create()
        model.create()
        assertTrue(model.state.value.saving)
        assertNull(model.state.value.createdProjectFolder)
        assertEquals(listOf("Project" to "project"), requests)
        assertEquals(originalApp, service.snapshot())
        pending.complete("created")
        runCurrent()
        assertEquals("created", model.state.value.createdProjectFolder)
        assertFalse(model.state.value.saving)
        assertEquals(originalApp, service.snapshot())
    }

    @Test fun failureKeepsTheDraftAndAllowsRetry() = runTest {
        var attempts = 0
        val model = draft(readyService(), mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers {
            if (++attempts == 1) Result.Failure("Folder exists") else Result.Success(Project("Created", "created"))
        } })
        model.create()
        assertEquals("Folder exists", model.state.value.projectError)
        assertEquals("Project", model.state.value.projectName)
        assertFalse(model.state.value.saving)
        model.create()
        assertEquals("created", model.state.value.createdProjectFolder)
        assertNull(model.state.value.projectError)
        assertEquals(2, attempts)
    }

    @Test fun correctingARejectedFolderClearsItsErrorBeforeRetry() = runTest {
        val error = "Enter a single folder name."
        val model = draft(readyService(), mockk<ProjectChats> {
            coEvery { create("Project", "bug/bash") } returns Result.Failure(error)
        })
        model.editProjectFolder("bug/bash")
        model.create()
        assertEquals(error, model.state.value.projectError)

        model.editProjectFolder("bug-bash")

        assertEquals("bug-bash", model.state.value.projectFolder)
        assertNull(model.state.value.projectError)
    }

    @Test fun readinessLossRejectsALateCreationResult() = runTest {
        val service = readyService()
        val pending = CompletableDeferred<String>()
        val model = draft(service, mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { withContext(NonCancellable) { Result.Success(Project("Late", pending.await())) } } })
        model.create()
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        service.update { it.copy(device = Readiness.Ready(DeviceControlState())) }
        pending.complete("late")
        runCurrent()
        assertNull(model.state.value.createdProjectFolder)
        assertTrue(model.state.value.setupRequired)
        assertFalse(model.state.value.saving)
        assertEquals("Project", model.state.value.projectName)
    }

    @Test fun destructionCancelsCreationAndNeverPublishesItsLateResult() = runTest {
        val pending = CompletableDeferred<String>()
        val model = draft(readyService(), mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { withContext(NonCancellable) { Result.Success(Project("Late", pending.await())) } } })
        val store = ViewModelStore()
        store.put("project", model)
        model.create()
        store.clear()
        pending.complete("late")
        runCurrent()
        assertNull(model.state.value.createdProjectFolder)
    }

    @Test fun draftRestoresWithoutSharingAnotherScreensDraft() {
        val saved = SavedStateHandle()
        val projects = mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers { Result.Success(Project("Created", "created")) } }
        val first = createNewProjectViewModel(saved, readyService(), projects)
        first.editProjectName("First")
        first.editProjectFolder("first")
        val restored = createNewProjectViewModel(saved, readyService(), projects)
        val independent = createNewProjectViewModel(SavedStateHandle(), readyService(), projects)
        assertEquals("First", restored.state.value.projectName)
        assertEquals("first", restored.state.value.projectFolder)
        assertEquals("", independent.state.value.projectName)
    }

    @Test fun unexpectedCreationFailuresKeepTheDraftAndAllowRetry() = runTest {
        for (message in listOf("Storage unavailable", null)) {
            var attempts = 0
            val model = draft(readyService(), mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers {
                if (++attempts == 1) throw IllegalStateException(message)
                Result.Success(Project("Created", "created"))
            } })
            model.create()
            assertEquals(message ?: "Could not create the project.", model.state.value.projectError)
            assertEquals("Project", model.state.value.projectName)
            assertEquals("project", model.state.value.projectFolder)
            assertFalse(model.state.value.saving)
            model.create()
            assertEquals("created", model.state.value.createdProjectFolder)
            assertNull(model.state.value.projectError)
        }
    }

    @Test fun anIncompleteDraftDoesNotStartCreation() = runTest {
        var requests = 0
        val model = createNewProjectViewModel(SavedStateHandle(), readyService(), mockk<ProjectChats> { coEvery { create(any(), any()) } coAnswers {
            requests++
            Result.Success(Project("Created", "created"))
        } })
        model.create()
        model.editProjectName("Project")
        model.create()
        model.editProjectName(" ")
        model.editProjectFolder("folder")
        model.create()
        assertEquals(0, requests)
        assertFalse(model.state.value.saving)
        assertNull(model.state.value.createdProjectFolder)
    }
}
