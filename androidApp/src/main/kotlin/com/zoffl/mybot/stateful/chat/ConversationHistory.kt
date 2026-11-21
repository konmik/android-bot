package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionOperation
import com.zoffl.mybot.gateway.runtime.isRejected
import com.zoffl.mybot.gateway.runtime.isSnapshot
import com.zoffl.mybot.gateway.runtime.operation
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.gateway.runtime.chatMessage
import com.zoffl.mybot.gateway.runtime.nativeActivity
import com.zoffl.mybot.gateway.runtime.thinkingLevel

fun ChatState.receive(event: SessionEvent): ChatState {
    if (event.isSnapshot) return receiveHistory(event.data!!).copy(error = event.error).receiveNativeStatus(event)
    val operation = event.operation
    if (event.isRejected) {
        if (operation == SessionOperation.History) return copy(loadingHistory = false,
            historyError = event.error ?: "Could not load older messages.")
        return copy(phase = if (phase == ChatPhase.Starting) ChatPhase.Failed else phase,
            error = event.error ?: "${BuildConfig.APP_NAME} rejected the request.")
    }
    return when (operation) {
        SessionOperation.State -> receiveNativeStatus(event)
        SessionOperation.History -> receiveNativeStatus(event).receiveHistory(event.data!!).copy(loadingHistory = false, historyError = null)
        SessionOperation.Messages, SessionOperation.Stop, SessionOperation.Clear -> receiveNativeStatus(event).receiveHistory(event.data!!)
            .copy(loadingHistory = false, historyError = null, error = event.error)
        SessionOperation.Prompt, SessionOperation.Steer -> this
        null -> this
    }
}

private fun ChatState.receiveHistory(data: SessionResponseData): ChatState = copy(
    messages = data.messages.mapNotNull(::chatMessage),
    completedAssistantMessage = data.completedAssistantMessage,
    historyCursor = data.historyCursor,
    historyPageRevision = if (historyCursor == data.historyCursor) historyPageRevision else historyPageRevision + 1,
    hasOlderMessages = data.hasOlderMessages,
)

private fun ChatState.receiveNativeStatus(event: SessionEvent): ChatState {
    val data = event.data!!
    return copy(
        model = data.model,
        modelName = data.modelName,
        phase = if (data.isStreaming || data.isBusy) ChatPhase.Responding else ChatPhase.Ready,
        agentBusy = data.isBusy,
        thinkingLevel = thinkingLevel(data.thinkingLevel)!!,
        activity = event.nativeActivity(),
        activityMessage = data.activityMessage!!,
    )
}
