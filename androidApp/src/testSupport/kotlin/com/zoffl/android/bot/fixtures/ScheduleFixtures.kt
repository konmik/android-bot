package com.zoffl.android.bot.fixtures

import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

fun mockScheduledProjects(location: SessionLocation): ProjectChats = mockk {
    coEvery { forDirectory(location.cwd) } returns Result.Success(location)
}

fun mockScheduledConversations(location: SessionLocation, session: ProjectSession): ProjectSessionRegistry = mockk {
    every { acceptsDirectory(location.cwd) } returns true
    coEvery { activate() } returns Result.Success(Unit)
    coEvery { resolve(location) } returns Result.Success(session)
}
