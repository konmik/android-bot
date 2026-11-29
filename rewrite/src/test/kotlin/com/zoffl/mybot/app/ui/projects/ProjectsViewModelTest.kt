package com.zoffl.mybot.app.ui.projects

import android.util.Log
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val storage = mockk<ProjectStorage>()
    private lateinit var model: ProjectsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkStatic(Log::class)
        every { Log.e(any(), any()) } returns 0
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    @Test
    fun loadsSortedProjectsOnInit() = runViewModelTest {
        val release = MutableStateFlow(false)
        coEvery { storage.listProjects() } coAnswers {
            release.first { it }
            Result.Success(listOf("beta", "Alpha", "alpha"))
        }

        model = ProjectsViewModel(storage)
        assertEquals(ProjectsState.Loading, model.state.value)
        runCurrent()
        assertEquals(ProjectsState.Loading, model.state.value)

        release.value = true
        runCurrent()
        assertEquals(
            ProjectsState.Ready(listOf("Alpha", "alpha", "beta"), ProjectCreationState.Idle),
            model.state.value,
        )
    }

    @Test
    fun publishesUnavailableWhenInitialLoadFails() = runViewModelTest {
        coEvery { storage.listProjects() } returns Result.Failure("Disk error")

        model = ProjectsViewModel(storage)
        runCurrent()

        assertEquals(ProjectsState.Unavailable, model.state.value)
        model.createProject("new-project")
        runCurrent()
        coVerify(exactly = 0) { storage.createProject(any()) }
    }

    @Test
    fun createsProjectIgnoresConcurrentRequestsAndClearsResult() = runViewModelTest {
        val release = MutableStateFlow(false)
        coEvery { storage.listProjects() } returns Result.Success(listOf("zeta"))
        coEvery { storage.createProject("alpha") } coAnswers {
            release.first { it }
            Result.Success("alpha")
        }

        model = ProjectsViewModel(storage)
        runCurrent()

        model.createProject("alpha")
        assertEquals(ProjectsState.Ready(listOf("zeta"), ProjectCreationState.Creating), model.state.value)

        model.createProject("ignored")
        model.clearCreationResult()
        assertEquals(ProjectsState.Ready(listOf("zeta"), ProjectCreationState.Creating), model.state.value)

        release.value = true
        runCurrent()
        assertEquals(ProjectsState.Ready(listOf("alpha", "zeta"), ProjectCreationState.Created), model.state.value)

        model.createProject("ignored-while-created")
        runCurrent()
        coVerify(exactly = 1) { storage.createProject(any()) }

        model.clearCreationResult()
        assertEquals(ProjectsState.Ready(listOf("alpha", "zeta"), ProjectCreationState.Idle), model.state.value)
    }

    @Test
    fun creationFailureCanBeRetriedOrCleared() = runViewModelTest {
        coEvery { storage.listProjects() } returns Result.Success(listOf("existing"))
        coEvery { storage.createProject("bad") } returns Result.Failure("Already exists.")
        coEvery { storage.createProject("good") } returns Result.Success("good")

        model = ProjectsViewModel(storage)
        runCurrent()

        model.createProject("bad")
        runCurrent()
        assertEquals(
            ProjectsState.Ready(listOf("existing"), ProjectCreationState.Failed("Already exists.")),
            model.state.value,
        )

        model.createProject("good")
        runCurrent()
        assertEquals(
            ProjectsState.Ready(listOf("existing", "good"), ProjectCreationState.Created),
            model.state.value,
        )

        model.clearCreationResult()
        assertEquals(
            ProjectsState.Ready(listOf("existing", "good"), ProjectCreationState.Idle),
            model.state.value,
        )
    }

    private fun runViewModelTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }
}
