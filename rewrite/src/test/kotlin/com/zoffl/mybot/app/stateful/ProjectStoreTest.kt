package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectStoreTest {
    @Test
    fun startsInLoadingAndSortsProjectsCaseInsensitively() = withStore { snapshots, _, store ->
        assertEquals(ProjectsState.Loading, store.state.value)
        runCurrent()
        assertEquals(ProjectsState.Loading, store.state.value)

        snapshots.send(Result.Success(listOf("beta", "Alpha", "alpha")))
        runCurrent()

        assertEquals(
            ProjectsState.Ready(listOf("Alpha", "alpha", "beta")),
            store.state.value,
        )
    }

    @Test
    fun updatesReadyListWhenSubsequentSnapshotsArrive() = withStore { snapshots, _, store ->
        snapshots.send(Result.Success(listOf("zeta", "alpha")))
        runCurrent()
        assertEquals(ProjectsState.Ready(listOf("alpha", "zeta")), store.state.value)

        snapshots.send(Result.Success(listOf("zeta", "alpha", "Beta")))
        runCurrent()
        assertEquals(ProjectsState.Ready(listOf("alpha", "Beta", "zeta")), store.state.value)

        snapshots.send(Result.Success(listOf("renamed", "Beta")))
        runCurrent()
        assertEquals(ProjectsState.Ready(listOf("Beta", "renamed")), store.state.value)

        snapshots.send(Result.Success(emptyList()))
        runCurrent()
        assertEquals(ProjectsState.Ready(emptyList()), store.state.value)
    }

    @Test
    fun transitionsToUnavailableOnFailureSnapshot() = withStore { snapshots, _, store ->
        snapshots.send(Result.Failure("Disk error"))
        runCurrent()

        assertEquals(ProjectsState.Unavailable, store.state.value)
    }

    @Test
    fun createProjectDelegatesToStorageAndUpdatesStateFromSnapshots() = withStore { snapshots, storage, store ->
        snapshots.send(Result.Success(listOf("zeta")))
        runCurrent()

        coEvery { storage.createProject("Alpha") } returns Result.Success("Alpha")
        coEvery { storage.createProject("bad") } returns Result.Failure("Already exists.")

        val created = store.createProject("Alpha")
        assertEquals(Result.Success("Alpha"), created)
        assertEquals(ProjectsState.Ready(listOf("zeta")), store.state.value)

        snapshots.send(Result.Success(listOf("zeta", "Alpha")))
        runCurrent()
        assertEquals(ProjectsState.Ready(listOf("Alpha", "zeta")), store.state.value)

        val failed = store.createProject("bad")
        assertEquals(Result.Failure("Already exists."), failed)
        assertEquals(ProjectsState.Ready(listOf("Alpha", "zeta")), store.state.value)
    }

    private fun withStore(
        block: suspend TestScope.(Channel<Result<List<String>, String>>, ProjectStorage, ProjectStore) -> Unit,
    ) = runTest {
        val snapshots = Channel<Result<List<String>, String>>(Channel.UNLIMITED)
        val io = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> {
            every { this@mockk.io } returns io
        }
        val storage = mockk<ProjectStorage> {
            coEvery { receiveProjects() } coAnswers {
                snapshots.receiveCatching().getOrNull() ?: Result.Failure("Closed")
            }
        }
        val store = ProjectStore(storage, dispatchers)
        try {
            block(snapshots, storage, store)
        } finally {
            snapshots.close()
            runCurrent()
        }
    }
}
