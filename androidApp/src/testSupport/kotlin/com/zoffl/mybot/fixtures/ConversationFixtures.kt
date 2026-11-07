package com.zoffl.mybot.fixtures

import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.ConversationEventReader
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.readConversationEvents
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CoroutineDispatcher

fun conversationSession(
    origin: ConversationOrigin = ConversationOrigin.OpenChat,
    deviceControl: AndroidDeviceControl,
    reservations: AgentRuntimeReservations,
    ioDispatcher: CoroutineDispatcher,
    readEvents: ConversationEventReader = ::readConversationEvents,
    openConnection: suspend (String) -> Result<AgentConnection, String>,
): ConversationSession {
    val lane = ioDispatcher.limitedParallelism(1)
    val device = ConversationDeviceLease(deviceControl, origin, lane)
    val gateway = PiSessionGateway(reservations, ioDispatcher, readEvents) { device.connect(openConnection) }
    return ConversationSession(gateway, device, lane, origin)
}
