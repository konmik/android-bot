package com.zoffl.mybot.fixtures

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationOrigin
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
    val lane = ioDispatcher.limitedParallelism(1)
    val device = ConversationDeviceLease(deviceControl, SessionLocation(savedId, directory, cwd, origin), lane)
    val gateway = PiSessionGateway(host, ioDispatcher)
    return ConversationSession(gateway, device, lane, origin).also { it.start(directory, savedId, cwd) }
}
