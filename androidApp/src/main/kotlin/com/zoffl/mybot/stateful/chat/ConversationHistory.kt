package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.runtime.PiSessionEvent
import com.zoffl.mybot.gateway.runtime.SessionSnapshot

fun ChatState.receive(event: PiSessionEvent): ChatState = when (event) {
    is PiSessionEvent.Snapshot -> receiveSnapshot(event.snapshot, event.error)
    is PiSessionEvent.HistoryReply -> if (event.accepted) {
        withData(data.copy(loadingHistory = false, historyError = null))
    } else {
        withData(data.copy(loadingHistory = false, historyError = event.error ?: "Could not load older messages."))
    }
    is PiSessionEvent.PromptReply -> if (event.accepted) this else reject(event.error)
    is PiSessionEvent.SteerReply -> if (event.accepted) this else reject(event.error)
    is PiSessionEvent.StopReply -> if (event.accepted) {
        val next = data.copy(loadingHistory = false, historyError = null)
        if (!next.agentBusy) ChatState.Ready(next) else ChatState.Responding(next, stopping = false)
    } else {
        val message = event.error ?: "${BuildConfig.APP_NAME} rejected the request."
        val next = data.copy(error = message)
        when (this) {
            is ChatState.Responding -> ChatState.Responding(next, stopping = false)
            is ChatState.Starting -> ChatState.Failed(next, message)
            else -> withData(next)
        }
    }
    is PiSessionEvent.ClearReply -> if (event.accepted) {
        val next = data.copy(loadingHistory = false, historyError = null, error = null)
        if (next.agentBusy) ChatState.Responding(next) else ChatState.Ready(next)
    } else {
        val message = event.error ?: "${BuildConfig.APP_NAME} rejected the request."
        val next = data.copy(error = message)
        when (this) {
            is ChatState.Clearing -> if (next.agentBusy) ChatState.Responding(next) else ChatState.Ready(next)
            is ChatState.Starting -> ChatState.Failed(next, message)
            else -> withData(next)
        }
    }
    is PiSessionEvent.Fatal -> ChatState.Failed(data.copy(agentBusy = false, loadingHistory = false, error = event.error), event.error)
}

private fun ChatState.reject(error: String?): ChatState {
    val message = error ?: "${BuildConfig.APP_NAME} rejected the request."
    val next = data.copy(error = message)
    return if (this is ChatState.Starting) ChatState.Failed(next, message) else withData(next)
}

private fun ChatState.receiveSnapshot(snapshot: SessionSnapshot, error: String?): ChatState {
    val nextData = data.copy(
        model = snapshot.model,
        modelName = snapshot.modelName,
        messages = snapshot.messages,
        completedAssistantMessage = snapshot.completedAssistantMessage,
        historyCursor = snapshot.historyCursor,
        historyPageRevision = if (data.historyCursor == snapshot.historyCursor) data.historyPageRevision else data.historyPageRevision + 1,
        hasOlderMessages = snapshot.hasOlderMessages,
        agentBusy = snapshot.isBusy,
        thinkingLevel = snapshot.thinkingLevel,
        activity = snapshot.activity,
        activityMessage = snapshot.activityMessage,
        error = error,
    )
    return when {
        this is ChatState.Clearing -> ChatState.Clearing(nextData)
        snapshot.isStreaming || snapshot.isBusy -> ChatState.Responding(nextData, stopping = (this as? ChatState.Responding)?.stopping == true)
        else -> ChatState.Ready(nextData)
    }
}
