package com.zoffl.mybot.app.ui.projects

import com.zoffl.mybot.app.stateful.ProjectStore
import com.zoffl.mybot.app.stateful.ProjectsState
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectsViewModelTest {
    private val storeState = MutableStateFlow<ProjectsState>(ProjectsState.Loading)
    private val projectStore = mockk<ProjectStore> {
        every { state } returns storeState
    }

    @Test
    fun exposesLiveStoreState() {
        val model = ProjectsViewModel(projectStore)
        assertEquals(ProjectsState.Loading, model.state.value)

        storeState.value = ProjectsState.Ready(listOf("alpha"))
        assertEquals(ProjectsState.Ready(listOf("alpha")), model.state.value)

        storeState.value = ProjectsState.Ready(listOf("alpha", "external"))
        assertEquals(ProjectsState.Ready(listOf("alpha", "external")), model.state.value)

        storeState.value = ProjectsState.Unavailable
        assertEquals(ProjectsState.Unavailable, model.state.value)
    }

    @Test
    fun createProjectDelegatesToStore() = runTest {
        coEvery { projectStore.createProject("good") } returns Result.Success("good")
        coEvery { projectStore.createProject("bad") } returns Result.Failure("Already exists.")

        val model = ProjectsViewModel(projectStore)

        assertEquals(Result.Success("good"), model.createProject("good"))
        assertEquals(Result.Failure("Already exists."), model.createProject("bad"))
    }
}
