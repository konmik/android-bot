package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.SessionLocation
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher

class ConversationSessionFactory(
    private val host: AgentHostGateway,
    private val device: AndroidDeviceControl,
    private val dispatcher: CoroutineDispatcher,
) {
    fun open(location: SessionLocation, directory: File?): ConversationSession {
        val conversation = ConversationSession(
            PiSessionGateway(host, dispatcher), ConversationDeviceLease(device, location, dispatcher), dispatcher,
        )
        conversation.start(directory, location.id, location.cwd)
        return conversation
    }
}
