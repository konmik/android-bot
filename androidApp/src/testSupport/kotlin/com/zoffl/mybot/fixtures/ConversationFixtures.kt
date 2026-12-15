package com.zoffl.mybot.fixtures

import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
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
