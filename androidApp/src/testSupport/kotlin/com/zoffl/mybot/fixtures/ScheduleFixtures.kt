package com.zoffl.mybot.fixtures

import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectChangeReservation
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

fun mockScheduledProjects(location: SessionLocation): StoredProjectRepository = mockk {
    coEvery { forDirectory(location.cwd) } returns Result.Success(location)
}

fun mockScheduledConversations(location: SessionLocation, session: ProjectSession): ProjectSessionRegistry = mockk {
    coEvery { reserveProjectChange() } returns Result.Success(ProjectChangeReservation())
    coEvery { releaseProjectChange(any()) } returns Unit
    every { acceptsDirectory(location.cwd) } returns true
    coEvery { activate() } returns Result.Success(Unit)
    coEvery { resolve(location) } returns Result.Success(session)
}
