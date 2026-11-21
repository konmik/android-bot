package com.zoffl.mybot.fixtures

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSessionFactory
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher

fun conversationSession(
    origin: ConversationOrigin = ConversationOrigin.OpenChat,
    deviceControl: AndroidDeviceControl,
    host: AgentHostGateway,
    ioDispatcher: CoroutineDispatcher,
    savedId: String = UUID.randomUUID().toString(),
    directory: File? = null,
    cwd: String = "/workspace",
): ConversationSession {
    return ConversationSessionFactory(host, deviceControl, ioDispatcher).open(SessionLocation(savedId, cwd, origin), directory)
}
