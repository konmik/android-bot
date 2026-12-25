package com.zoffl.android.bot.fixtures

import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher

fun conversationSession(
    origin: ConversationOrigin = ConversationOrigin.OpenChat,
    deviceControl: AndroidDeviceControl,
    host: AgentHostGateway,
    ioDispatcher: CoroutineDispatcher,
    savedId: String = UUID.randomUUID().toString(),
    cwd: String = "/workspace",
    store: ProjectStore = mockk { coEvery { readInstructions(any()) } returns Result.Success(null) },
): ProjectSession = ProjectSession(host, deviceControl, store, mockDispatchers(ioDispatcher), SessionLocation(savedId, cwd, origin))
